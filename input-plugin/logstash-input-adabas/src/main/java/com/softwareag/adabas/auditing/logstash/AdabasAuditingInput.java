/*
 * Copyright © 2025 Software GmbH, Darmstadt, Germany and/or its licensors
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 */

package com.softwareag.adabas.auditing.logstash;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.softwareag.adabas.collector.sdk.DataObject;
import com.softwareag.adabas.replicatorparser.metadata.FileBasedMetadataRepository;
import com.softwareag.adabas.replicatorparser.metadata.InMemoryMetadataRepository;
import com.softwareag.adabas.replicatorparser.metadata.MetadataRepository;

import co.elastic.logstash.api.Configuration;
import co.elastic.logstash.api.Context;
import co.elastic.logstash.api.Input;
import co.elastic.logstash.api.LogstashPlugin;
import co.elastic.logstash.api.Password;
import co.elastic.logstash.api.PluginConfigSpec;

/**
 * Receives the audit data of the Adabas Auditing Server (AUD) from an EntireX Broker service.
 *
 * <p>
 * AUD sends its audit data in the URB format of the Event Replicator. The input parses every Broker
 * message with the replication-binary-parser (version 3.1.0 or later) and passes one event per
 * audited command, with the {@link DataObject} of {@link AuditMapper} in the field
 * {@value #EVENT_FIELD}. The filter {@code adabas_guardium_filter} maps it to the Guardium record.
 *
 * <p>
 * AUD sends the GFFT of a file in the message stream, in front of its audit records. The input
 * receives the messages in the order AUD sent them, so it knows the GFFT when the records come; with
 * {@code metadataPath} it also keeps the GFFTs across restarts.
 *
 * <p>
 * The messages are received in units of work: a unit is committed at Broker after the events of
 * its messages have been passed to Logstash. If that fails, the unit is backed out and Broker sends
 * it again, so that no audit data is lost. The parser then starts again: it is given the committed
 * messages that it needs to continue a transaction begun before the unit, then the messages of the
 * unit again; the events of the messages already passed on are not passed again. Delivery is at
 * least once: a command passed on when the input stops can be passed on again after the restart
 * (see {@link #emitPending}). The input does not end while Broker cannot be reached: it
 * tries again every {@code retryInterval} seconds and logs an error after every
 * {@code retryCount + 1} failed attempts in a row. With {@code captureFile} every message received is
 * also written unchanged to a file (see {@link CaptureFile}), to replay the stream in tests.
 */
// class name must match plugin name
@LogstashPlugin(name = "adabas_auditing_input")
public class AdabasAuditingInput implements Input {

    // log4j2 logger
    private static final Logger logger = LogManager.getLogger(AdabasAuditingInput.class);

    /** Field of the event with the audited command, the default source of the filter. */
    public static final String EVENT_FIELD = "adabas-auditing";
    /** Key in {@value #EVENT_FIELD} of the error of a message that cannot be parsed. */
    public static final String PARSE_ERROR = "parseError";
    /** Key in {@value #EVENT_FIELD} of the Base64 encoded message that cannot be parsed. */
    public static final String MESSAGE = "message";

    /** Host name or IP address of the EntireX Broker. */
    public static final PluginConfigSpec<String> HOST_CONFIG = PluginConfigSpec.stringSetting("host", "localhost");
    /** Port of the EntireX Broker, 1 to 65535. */
    public static final PluginConfigSpec<Long> PORT_CONFIG = PluginConfigSpec.numSetting("port", 3000);
    /** Class of the Broker service to which AUD sends the audit data. */
    public static final PluginConfigSpec<String> BROKER_CLASS_CONFIG = PluginConfigSpec.stringSetting("brokerClass",
            "class");
    /** Server of the Broker service to which AUD sends the audit data. */
    public static final PluginConfigSpec<String> BROKER_SERVER_CONFIG = PluginConfigSpec.stringSetting("brokerServer",
            "server");
    /** Service name of the Broker service to which AUD sends the audit data. */
    public static final PluginConfigSpec<String> BROKER_SERVICE_CONFIG = PluginConfigSpec.stringSetting("brokerService",
            "service");
    /** User ID for the logon to Broker; required, there is no default user. */
    public static final PluginConfigSpec<String> USER_CONFIG = PluginConfigSpec.requiredStringSetting("user");
    /**
     * Token of the user for the logon to Broker; empty for none. A password setting, so that Logstash
     * does not show it either; not written to the log.
     */
    public static final PluginConfigSpec<Password> TOKEN_CONFIG = PluginConfigSpec.passwordSetting("token");
    /**
     * Seconds between two attempts to reach Broker, and the pause after a receive error or a message
     * that is given back; 1 or more.
     */
    public static final PluginConfigSpec<Long> RETRY_INTERVAL_CONFIG = PluginConfigSpec.numSetting("retryInterval",
            5);
    /**
     * Retries before the input reacts, 0 or more: after {@code retryCount + 1} receive errors in a row
     * it connects again, and every {@code retryCount + 1}-th failed connection attempt in a row is
     * logged as an error instead of a warning. The input never gives up.
     */
    public static final PluginConfigSpec<Long> RETRY_COUNT_CONFIG = PluginConfigSpec.numSetting("retryCount", 10);
    /** Seconds a receive waits for a message before it is repeated; 1 or more. */
    public static final PluginConfigSpec<Long> WAIT_TIME_CONFIG = PluginConfigSpec.numSetting("waitTime", 30);
    /** Receive buffer length in bytes; Broker adjusts it to a longer message. */
    public static final PluginConfigSpec<Long> RECEIVE_LENGTH_CONFIG = PluginConfigSpec.numSetting("receiveLength",
            32767);
    /** Not used: checked to be from 0 to 9 and logged only. Accepted for existing configurations. */
    public static final PluginConfigSpec<Long> COMPESSION_CONFIG = PluginConfigSpec.numSetting("compression", 0);
    /**
     * URL of the metadata REST server of the former UAB format. Not used any more: AUD sends the GFFT
     * in the message stream. Still accepted, so that existing configurations keep working.
     */
    public static final PluginConfigSpec<String> REST_URL_CONFIG = PluginConfigSpec.stringSetting("restURL", "");
    /**
     * File to which every Broker message is appended unchanged, to replay the stream in tests; empty
     * for none. See {@link CaptureFile} for the format.
     */
    public static final PluginConfigSpec<String> CAPTURE_FILE_CONFIG = PluginConfigSpec.stringSetting("captureFile",
            "");
    /**
     * Directory in which the GFFTs that AUD sends are stored, so that they are known after a restart;
     * empty keeps them in memory only.
     */
    public static final PluginConfigSpec<String> METADATA_PATH_CONFIG = PluginConfigSpec
            .stringSetting("metadataPath", "");

    private final String id;

    // input plugin parameters
    private final String host;
    private final int port;
    private final String brokerClass;
    private final String brokerServer;
    private final String brokerService;
    private final String user;
    private final String token;
    private final long retryInterval;
    private final int retryCount;
    private final String waitTime;
    private final int receiveLength;
    private final int compression;
    private final String restURL;
    private final String captureFileName;
    private CaptureFile captureFile;
    private final String metadataPath;
    private final MetadataRepository metadataRepository;
    private AuditMapper mapper;
    /** Pause after a failed attempt or a message given back; {@code retryInterval}, in milliseconds. */
    private long retryPauseMillis;

    private final BrokerConnection connection;
    /** The messages of the unit of work received since the last commit, in the order received. */
    private final List<Received> unit = new ArrayList<>();
    /**
     * The messages of the unit of work given back to Broker, which sends them again in this order;
     * they are captured already, and the events of those marked as emitted are passed on already.
     */
    private final Deque<Received> givenBack = new ArrayDeque<>();
    /**
     * The committed messages that a new parser must see to know what the parser keeps across
     * messages (the last transaction begin and record): the last one whose first transaction begins
     * in it, and those after it that continue a transaction. See {@link #committed}.
     */
    private final List<byte[]> parserState = new ArrayList<>();
    private long parserStateBytes;
    /**
     * Whether the transaction continued in {@link #parserState} was too long to keep: the messages
     * that continue it are not kept, until a message begins a transaction again.
     */
    private boolean parserStateLost;
    /** Most bytes kept in {@link #parserState}; a longer transaction is not restored after a backout. */
    static final long MAX_PARSER_STATE_BYTES = 64L * 1024 * 1024;
    private long maxParserStateBytes = MAX_PARSER_STATE_BYTES;

    private final CountDownLatch stopRequest = new CountDownLatch(1);
    private final CountDownLatch done = new CountDownLatch(1);
    private volatile boolean stopped;

    /**
     * Creates the input for the EntireX Broker of the configuration; the constructor that Logstash
     * calls.
     *
     * @param id      ID of the plugin in the pipeline
     * @param config  settings of the plugin
     * @param context context of the pipeline, not used; Logstash needs this constructor
     * @throws IllegalArgumentException if {@code user} is missing or empty, or a numeric setting is no
     *                                  number or outside its range
     */
    public AdabasAuditingInput(String id, Configuration config, Context context) {
        this(id, config, (BrokerConnection) null);
    }

    /**
     * Creates the input with the connection to receive from, for tests; {@code null} for the EntireX
     * Broker of the configuration.
     */
    AdabasAuditingInput(String id, Configuration config, BrokerConnection connection) {
        // constructors should validate configuration options
        this.id = id;

        host = config.get(HOST_CONFIG);
        port = intSetting(config, PORT_CONFIG, 1, 65535);
        brokerClass = config.get(BROKER_CLASS_CONFIG);
        brokerServer = config.get(BROKER_SERVER_CONFIG);
        brokerService = config.get(BROKER_SERVICE_CONFIG);
        user = config.get(USER_CONFIG) == null ? "" : config.get(USER_CONFIG).trim();
        if (user.isEmpty()) {
            throw new IllegalArgumentException("Setting '" + USER_CONFIG.name() + "' is required");
        }
        final Password password = config.get(TOKEN_CONFIG);
        token = password == null || password.getPassword() == null ? "" : password.getPassword();
        retryInterval = intSetting(config, RETRY_INTERVAL_CONFIG, 1, Integer.MAX_VALUE);
        retryPauseMillis = TimeUnit.SECONDS.toMillis(retryInterval);
        retryCount = intSetting(config, RETRY_COUNT_CONFIG, 0, Integer.MAX_VALUE);
        waitTime = intSetting(config, WAIT_TIME_CONFIG, 1, Integer.MAX_VALUE) + "s";
        receiveLength = intSetting(config, RECEIVE_LENGTH_CONFIG, 1, Integer.MAX_VALUE);
        compression = intSetting(config, COMPESSION_CONFIG, 0, 9);
        restURL = config.get(REST_URL_CONFIG);
        captureFileName = config.get(CAPTURE_FILE_CONFIG).trim();
        metadataPath = config.get(METADATA_PATH_CONFIG).trim();
        metadataRepository = metadataRepository(metadataPath);
        mapper = new AuditMapper(metadataRepository);
        this.connection = connection != null ? connection
                : new EntireXConnection(host, port, user, token, brokerClass + "/" + brokerServer + "/" + brokerService,
                        waitTime, receiveLength);
    }

    /** Sets the most bytes kept in {@link #parserState}, for tests with short messages. */
    void maxParserStateBytes(final long bytes) {
        maxParserStateBytes = bytes;
    }

    /** Sets the pause after a failed attempt in milliseconds, for tests that must not wait. */
    void retryPause(final long millis) {
        retryPauseMillis = millis;
    }

    /** Repository in the directory {@code metadataPath}, or in memory if it is empty. */
    static MetadataRepository metadataRepository(String metadataPath) {
        return metadataPath == null || metadataPath.isEmpty() ? new InMemoryMetadataRepository()
                : new FileBasedMetadataRepository(metadataPath);
    }

    /**
     * Logs the settings, connects to Broker and passes the events of the messages to the consumer
     * until {@link #stop()} is called. Closes the connection and the capture file at the end.
     */
    @Override
    public void start(Consumer<Map<String, Object>> consumer) {

        logger.info("Starting Adabas Auditing input plugin");
        logger.info("Host ............ {}", host);
        logger.info("Port ............ {}", port);
        logger.info("Broker Class .... {}", brokerClass);
        logger.info("Broker Server ... {}", brokerServer);
        logger.info("Broker Service .. {}", brokerService);
        logger.info("User ............ {}", user);
        logger.info("Token ........... {}", token.isEmpty() ? "" : "********");
        logger.info("Retry Interval .. {}s", retryInterval);
        logger.info("Retry Count ..... {}", retryCount);
        logger.info("Wait Time ....... {}", waitTime);
        logger.info("Receive Length .. {}", receiveLength);
        logger.info("Compression ..... {}", compression);
        logger.info("Metadata Path ... {}", metadataPath.isEmpty() ? "(in memory)" : metadataPath);
        if (!restURL.isEmpty()) {
            logger.warn("restURL is not used any more and is ignored: AUD sends the GFFT with the audit data");
        }
        openCaptureFile();

        try {
            receiveUntilStopped(consumer);
            emitPending(consumer);
        } finally {
            stopped = true;
            connection.close();
            closeCaptureFile();
            done.countDown();
        }
    }

    /**
     * Receives the messages and passes their events on until the input is stopped. After
     * {@code retryCount + 1} receive errors in a row it connects again. Logstash does not restart a Java
     * input that ends, so the input keeps trying while Broker cannot be reached.
     */
    private void receiveUntilStopped(final Consumer<Map<String, Object>> consumer) {
        if (!connect()) {
            return;
        }
        int failures = 0;
        while (!stopped) {
            final byte[] message;
            try {
                message = connection.receive();
            } catch (Exception e) {
                if (stopped) {
                    return;
                }
                failures++;
                logger.error("Message cannot be received from Broker service {} (error {} of {} in a row): {}",
                        connection.name(), failures, retryCount + 1, e.toString());
                if (failures <= retryCount) {
                    if (!pause()) {
                        return;
                    }
                } else {
                    logger.warn("Connecting again to Broker service {}", connection.name());
                    connection.close();
                    unitGivenBack(); // Broker sends the messages not committed again
                    if (!connect()) {
                        return;
                    }
                    failures = 0;
                }
                continue;
            }
            failures = 0;
            if (message != null) {
                handle(message, consumer);
            }
        }
    }

    /**
     * Opens the connection, every {@code retryInterval} seconds until it is open or the input is
     * stopped. A failed attempt is a warning; after every {@code retryCount + 1} failed attempts in a
     * row it is an error.
     *
     * @return {@code false} if the input was stopped first
     */
    private boolean connect() {
        for (long attempt = 1;; attempt++) {
            if (stopped) { // stop() before start(), or while the last attempt failed
                return false;
            }
            try {
                connection.open();
                logger.info("Connected to Broker service {}", connection.name());
                return true;
            } catch (Exception e) {
                connection.close();
                if (stopped) {
                    return false;
                }
                if (attempt % (retryCount + 1L) == 0) {
                    logger.error("Broker service {} cannot be reached after {} attempts, next attempt in {}s: {}",
                            connection.name(), attempt, retryInterval, e.toString());
                } else {
                    logger.warn("Broker service {} cannot be reached (attempt {}), next attempt in {}s: {}",
                            connection.name(), attempt, retryInterval, e.toString());
                }
                if (!pause()) {
                    return false;
                }
            }
        }
    }

    /**
     * Captures the message, passes its events on and commits the unit of work when it is complete. If
     * that fails, the unit is given back to Broker, which sends all its messages again, so that no
     * audit data is lost. A message sent again is captured once only, and the events of a message
     * that were passed on completely are not passed again; it is still parsed, so that the parser,
     * which starts again with the unit, knows its transactions. An {@link Error} gives the unit back
     * as well, then ends the input.
     */
    private void handle(final byte[] message, final Consumer<Map<String, Object>> consumer) {
        final Received again = takeGivenBack(message);
        if (again == null) {
            capture(message);
        }
        final Received received = new Received(message, again != null && again.emitted);
        unit.add(received);
        try {
            if (received.emitted) {
                logger.debug("Broker message of {} bytes received again, its events are passed on already",
                        message.length);
                toEvents(mapper, message); // only for the state of the parser
            } else {
                emit(message, consumer);
                received.emitted = true;
            }
            received.continuity = mapper.lastContinuity();
            if (connection.commit()) {
                committed();
            }
        } catch (Exception e) {
            logger.error("Message of {} bytes cannot be processed, its unit of work of {} messages is given back "
                    + "to Broker: {}", message.length, unit.size(), AuditMapper.printable(e), e);
            giveBack();
            pause();
        } catch (Error e) {
            logger.error("Message of {} bytes cannot be processed, its unit of work of {} messages is given back "
                    + "to Broker and the input ends: {}", message.length, unit.size(), AuditMapper.printable(e), e);
            giveBack();
            throw e;
        }
    }

    /**
     * The message as given back before, if Broker sends the given back messages in order; otherwise
     * the messages given back are forgotten and {@code null} is returned.
     */
    private Received takeGivenBack(final byte[] message) {
        final Received next = givenBack.poll();
        if (next == null || Arrays.equals(next.message, message)) {
            return next;
        }
        logger.warn("Broker sends another message than the {} given back; they are not expected any more",
                givenBack.size() + 1);
        givenBack.clear();
        return null;
    }

    private void giveBack() {
        try {
            connection.backout();
        } catch (Exception backout) {
            logger.warn("Unit of work cannot be given back to Broker: {}", backout.toString());
        }
        unitGivenBack();
    }

    /**
     * Notes that the unit is committed, and keeps of its messages those that a new parser needs to
     * continue a transaction after a backout: a message whose first transaction begins in it replaces
     * the messages kept, one that continues a transaction is added to them.
     */
    private void committed() {
        for (final Received received : unit) {
            switch (received.continuity) {
                case BEGINS -> {
                    clearParserState(false);
                    keepForParserState(received.message);
                }
                case CONTINUES -> {
                    if (!parserStateLost) { // without the begin, the messages cannot be parsed again
                        keepForParserState(received.message);
                    }
                }
                case NONE -> {
                    // the parser keeps what it had
                }
            }
        }
        unit.clear();
    }

    private void keepForParserState(final byte[] message) {
        if (parserStateBytes + message.length > maxParserStateBytes) {
            logger.warn("Transaction continued over more than {} bytes of messages: after a backout, its records "
                    + "that follow cannot be parsed", maxParserStateBytes);
            clearParserState(true);
            return;
        }
        parserState.add(message);
        parserStateBytes += message.length;
    }

    /** Forgets the messages kept for the parser; {@code lost} if the transaction they continue is lost. */
    private void clearParserState(final boolean lost) {
        parserState.clear();
        parserStateBytes = 0;
        parserStateLost = lost;
    }

    /**
     * Notes that Broker sends the messages of the unit again, and starts a new parser, so that it does
     * not see them twice. The new parser is given the committed messages that it needs to continue
     * the last transaction (see {@link #committed}); their events are not passed on again, but a
     * command that the mapper keeps back for the next message is known again. The GFFTs stay known in
     * the metadata repository.
     */
    private void unitGivenBack() {
        if (unit.isEmpty()) {
            return;
        }
        final List<Received> rest = new ArrayList<>(givenBack); // given back before, not received again yet
        givenBack.clear();
        givenBack.addAll(unit);
        givenBack.addAll(rest);
        unit.clear();
        mapper = new AuditMapper(metadataRepository);
        for (final byte[] message : parserState) {
            toEvents(mapper, message); // only for the state of the parser
        }
        logger.info("Parser started again after {} committed messages, for the {} messages given back to Broker",
                parserState.size(), givenBack.size());
    }

    /** Waits the retry interval; {@code false} if the input is stopped meanwhile. */
    private boolean pause() {
        try {
            return !stopRequest.await(retryPauseMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopped = true;
            return false;
        }
    }

    /** Requests the input to stop; also ends a receive that waits for a message. */
    @Override
    public void stop() {
        stopped = true; // set flag to request cooperative stop of input
        stopRequest.countDown();
        connection.close(); // ends a receive that waits for a message
    }

    @Override
    public void awaitStop() throws InterruptedException {
        done.await(); // blocks until input has stopped
    }

    @Override
    public Collection<PluginConfigSpec<?>> configSchema() {
        // should return a list of all configuration options for this plugin
        return Arrays.asList(HOST_CONFIG, PORT_CONFIG, BROKER_CLASS_CONFIG,
                BROKER_SERVER_CONFIG, BROKER_SERVICE_CONFIG, USER_CONFIG, TOKEN_CONFIG, RETRY_INTERVAL_CONFIG,
                RETRY_COUNT_CONFIG, WAIT_TIME_CONFIG, RECEIVE_LENGTH_CONFIG, COMPESSION_CONFIG,
                REST_URL_CONFIG, CAPTURE_FILE_CONFIG, METADATA_PATH_CONFIG);
    }

    @Override
    public String getId() {
        return this.id;
    }

    /** Opens the capture file, if one is configured; an error leaves the messages uncaptured. */
    void openCaptureFile() {
        if (captureFileName.isEmpty()) {
            return;
        }
        try {
            final Path file = Path.of(captureFileName);
            captureFile = CaptureFile.open(file);
            logger.info("Capture File .... {}", file.toAbsolutePath());
        } catch (IOException | InvalidPathException e) {
            logger.error("Capture file {} cannot be opened, messages are not captured: {}", captureFileName,
                    e.toString());
        }
    }

    /** A message of the current unit of work; emitted once all its events are passed on. */
    private static final class Received {
        final byte[] message;
        boolean emitted;
        /** How the message changed the state of the parser, once it is parsed. */
        AuditMapper.Continuity continuity = AuditMapper.Continuity.NONE;

        Received(final byte[] message, final boolean emitted) {
            this.message = message;
            this.emitted = emitted;
        }
    }

    /** Captures one Broker message, if configured, and passes its events to the consumer. */
    void process(final byte[] message, final Consumer<Map<String, Object>> consumer) {
        capture(message);
        emit(message, consumer);
    }

    /** Passes the events of one Broker message to the consumer. */
    private void emit(final byte[] message, final Consumer<Map<String, Object>> consumer) {
        logger.debug("Broker message of {} bytes received", message.length);
        for (Map<String, Object> event : toEvents(mapper, message)) {
            consumer.accept(event);
        }
    }

    /**
     * Passes on the command that the mapper keeps back for a message that would complete it (see
     * {@link AuditMapper#flush()}); when the input stops, no message follows.
     *
     * <p>
     * Usually its message is committed at Broker already, so the command would be lost otherwise. If
     * the unit of work of its message is not committed yet when the input stops (for example, the
     * commit failed or the connection was closed first), Broker sends that message again after the
     * restart and the command is passed on a second time. The input prefers this duplicate to a lost
     * audit record: delivery is at least once, and a warning is logged when it may happen.
     */
    void emitPending(final Consumer<Map<String, Object>> consumer) {
        if ((!unit.isEmpty() || !givenBack.isEmpty()) && mapper.hasPending()) {
            logger.warn("Input stops with {} messages not committed at Broker: the command kept back is passed on "
                    + "now and may be passed on again when Broker sends its message again",
                    unit.size() + givenBack.size());
        }
        try {
            for (Map<String, Object> event : toEvents(mapper.flush())) {
                consumer.accept(event);
            }
        } catch (RuntimeException e) {
            logger.error("Command kept back for the next message cannot be passed on: {}", AuditMapper.printable(e), e);
        }
    }

    /** Appends the message to the capture file, if any; a write error stops the capture, not the input. */
    private void capture(final byte[] message) {
        if (captureFile == null) {
            return;
        }
        try {
            captureFile.write(message);
        } catch (IOException e) {
            logger.error("Capture file {} cannot be written, capture stopped: {}", captureFileName, e.toString());
            closeCaptureFile();
        }
    }

    private void closeCaptureFile() {
        if (captureFile != null) {
            try {
                captureFile.close();
            } catch (IOException e) {
                logger.warn("Capture file {} cannot be closed: {}", captureFileName, e.toString());
            }
            captureFile = null;
        }
    }

    /**
     * Returns a numeric setting that must be in the range.
     *
     * @throws IllegalArgumentException if it is no number or outside the range
     */
    static int intSetting(Configuration config, PluginConfigSpec<Long> spec, int min, int max) {
        long value = numSetting(config, spec);
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    "Setting '" + spec.name() + "' must be from " + min + " to " + max + ", but is " + value);
        }
        return (int) value;
    }

    /**
     * Returns a numeric setting that may also be given as a string. Logstash substitutes
     * {@code "${VAR}"} references as strings, which {@link Configuration#get} rejects for a
     * numeric setting, so that {@code port => "${BROKER_PORT}"} would not be possible otherwise.
     */
    static long numSetting(Configuration config, PluginConfigSpec<Long> spec) {
        Object value = config.contains(spec) ? config.getRawValue(spec) : null;
        if (value instanceof String) {
            String text = ((String) value).trim();
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Setting '" + spec.name() + "' must be a number, but is '" + text + "'", e);
            }
        }
        return config.get(spec);
    }

    /**
     * Returns the events of one Broker message: one per object of the mapper. A message whose URB
     * elements cannot be read (for example, cut off) gives one event with the error and the message,
     * Base64 encoded, so that it is not lost. A record whose payload cannot be parsed gives an event
     * with {@code notParsed} (see {@link AuditMapper#map}).
     */
    static List<Map<String, Object>> toEvents(AuditMapper mapper, byte[] message) {
        List<DataObject> objects;
        try {
            objects = mapper.map(message);
        } catch (RuntimeException e) {
            logger.error("AUD message of {} bytes cannot be parsed: {}", message.length, AuditMapper.printable(e), e);
            HashMap<String, Object> error = new HashMap<>();
            error.put(PARSE_ERROR, e.toString());
            error.put(MESSAGE, Base64.getEncoder().encodeToString(message));
            return Collections.singletonList(Collections.singletonMap(EVENT_FIELD, error));
        }
        return toEvents(objects);
    }

    /** One event per object. */
    private static List<Map<String, Object>> toEvents(List<DataObject> objects) {
        List<Map<String, Object>> events = new ArrayList<>(objects.size());
        for (DataObject object : objects) {
            events.add(Collections.singletonMap(EVENT_FIELD, convertToHashMap(object)));
        }
        return events;
    }

    /** Converts the object and the objects in it to maps, which a Logstash event can hold. */
    static HashMap<String, Object> convertToHashMap(DataObject object) {
        HashMap<String, Object> map = new HashMap<>();
        for (Map.Entry<String, Object> entry : object.getList().entrySet()) {
            map.put(entry.getKey(), convert(entry.getValue()));
        }
        return map;
    }

    private static Object convert(Object value) {
        if (value instanceof DataObject) {
            return convertToHashMap((DataObject) value);
        }
        if (value instanceof List<?>) {
            List<Object> list = new ArrayList<>();
            for (Object element : (List<?>) value) {
                list.add(convert(element));
            }
            return list;
        }
        return value;
    }
}
