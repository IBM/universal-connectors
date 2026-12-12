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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.ibm.guardium.universalconnector.commons.structures.Accessor;
import com.ibm.guardium.universalconnector.commons.structures.Construct;
import com.ibm.guardium.universalconnector.commons.structures.Data;
import com.ibm.guardium.universalconnector.commons.structures.ExceptionRecord;
import com.ibm.guardium.universalconnector.commons.structures.Record;
import com.ibm.guardium.universalconnector.commons.structures.Sentence;
import com.ibm.guardium.universalconnector.commons.structures.SentenceObject;
import com.ibm.guardium.universalconnector.commons.structures.SessionLocator;
import com.ibm.guardium.universalconnector.commons.structures.Time;

/**
 * Maps one audited command, as the input plug-in {@code adabas_auditing_input} passes it, to one
 * Guardium {@link Record}.
 *
 * <p>
 * The input parses the AUD messages (URB format of the Event Replicator) and passes every audited
 * command as a map with the sections {@code source}, {@code general}, {@code request}, {@code client},
 * {@code clientLuw}, {@code buffers}, {@code data}, {@code before} and {@code fileFields}; the fields
 * of the auditing server are under their long names in the GFFT, each in the section of its short
 * name. See {@link Constants}. The data and before images ({@code data}, {@code before}) are not
 * mapped: the record has the names of the fields the command accessed, not their values.
 *
 * <p>
 * Missing sections and fields are no error: a text that is missing is empty, a number that is missing,
 * no number or no whole number is 0.
 */
public final class Parser {

    private static final Logger logger = LogManager.getLogger(Parser.class);

    /** A field range of a format buffer, like {@code AA-AC}, with optional occurrences. */
    private static final Pattern FIELD_RANGE = Pattern.compile("([A-Za-z][A-Za-z0-9])\\d*-([A-Za-z][A-Za-z0-9])\\d*");
    /** An edit mask of a format buffer, {@code E1} to {@code E15}, after the format of a field. */
    private static final Pattern EDIT_MASK = Pattern.compile("[Ee](?:[1-9]|1[0-5])");
    /** A length of the format buffer, like {@code 8} or {@code 7.2}; not a spacing element like {@code 1X}. */
    private static final Pattern LENGTH = Pattern.compile("\\d+(?:\\.\\d+)?");

    private Parser() {
    }

    /**
     * The sections only an audited command has. The input plug-in gives every command
     * {@code fileFields}; a command whose base record is missing (for example, not parsed) has no
     * {@code general}, only the sections of the records that follow it.
     */
    private static final List<String> COMMAND_SECTIONS = List.of(Constants.SECTION_GENERAL,
            Constants.SECTION_REQUEST, Constants.SECTION_CLIENT, Constants.SECTION_CLIENT_LUW,
            Constants.SECTION_BUFFERS, Constants.SECTION_FILE_FIELDS);

    /**
     * Returns whether the map is an audited command, as opposed to a status element, a record that is
     * no AUD record or an error: only an audited command has one of the sections {@code general},
     * {@code request}, {@code client}, {@code clientLuw}, {@code buffers} or {@code fileFields}.
     * Status elements have {@code status}, records that are no AUD records only {@code source} and
     * {@code data} or {@code before}.
     *
     * @param audit the map in the source field of the event
     * @return whether it is an audited command
     */
    public static boolean isCommand(final Map<String, Object> audit) {
        return COMMAND_SECTIONS.stream().anyMatch(section -> audit.get(section) instanceof Map);
    }

    /**
     * Maps an audited command to a Guardium record.
     *
     * <ul>
     * <li>{@code dbName}: {@code source.databaseId}, else {@code request.DBID}; empty if both are 0</li>
     * <li>{@code sessionId}: {@code request.CMDID}; {@code appUserName}: {@code client.TPUSERID}</li>
     * <li>{@code time}: {@code general.TIMESTAMP}, else {@code source.commitTime}, else the current
     * time; UTC, in milliseconds</li>
     * <li>{@code accessor}: see {@link Command#accessor()}</li>
     * <li>{@code data}: one sentence, see {@link Command#data()}</li>
     * <li>{@code exception}: only if {@code request.RSPCODE} is not 0, of type
     * {@value Constants#SQL_ERROR}, with the description {@code Response Code <RSPCODE>(<RSPSUBCODE>)
     * received.} and the command code with the ISN, if any, like {@code L1 with ISN 1}</li>
     * </ul>
     *
     * @param audit the audited command: the map in the source field of the event, for which
     *              {@link #isCommand(Map)} is true
     * @return the Guardium record
     */
    public static Record parseRecord(final Map<String, Object> audit) {
        final Command command = new Command(audit);
        final Record record = new Record();
        // former UABIDBID
        long dbId = number(command.source, Constants.SOURCE_DATABASE_ID);
        if (dbId == 0) {
            dbId = number(command.request, Constants.ACBX_DBID);
        }
        record.setDbName(dbId != 0 ? String.valueOf(dbId) : Constants.UNKNOWN_STRING);
        record.setSessionId(text(command.request, Constants.RECORD_SESSION_ID));
        record.setSessionLocator(sessionLocator());
        record.setAppUserName(text(command.client, Constants.RECORD_APP_USER_NAME));
        record.setTime(command.time());
        record.setAccessor(command.accessor());
        record.setData(command.data());

        final long rspCode = number(command.request, Constants.ACBX_RSP_CODE);
        if (rspCode != 0) {
            final ExceptionRecord exceptionRecord = new ExceptionRecord();
            exceptionRecord.setExceptionTypeId(Constants.SQL_ERROR);
            exceptionRecord.setDescription("Response Code " + rspCode + "("
                    + number(command.request, Constants.ACBX_RSP_SUB_CODE) + ") received.");
            // ISNs start with 1: 0 or none is a command without ISN, like S1
            final long isn = number(command.request, Constants.ACBX_ISN);
            exceptionRecord.setSqlString(command.verb() + (isn > 0 ? " with ISN " + isn : ""));
            record.setException(exceptionRecord);
        }
        return record;
    }

    /**
     * The session locator: the audit records have no IP addresses or ports, so it has the defaults
     * ({@value Constants#DEFAULT_IP}, port {@value SessionLocator#PORT_DEFAULT}).
     */
    private static SessionLocator sessionLocator() {
        final SessionLocator sessionLocator = new SessionLocator();
        sessionLocator.setIpv6(false);
        sessionLocator.setClientIp(Constants.DEFAULT_IP);
        sessionLocator.setClientPort(SessionLocator.PORT_DEFAULT);
        sessionLocator.setServerIp(Constants.DEFAULT_IP);
        sessionLocator.setServerPort(SessionLocator.PORT_DEFAULT);
        sessionLocator.setClientIpv6(Constants.UNKNOWN_STRING);
        sessionLocator.setServerIpv6(Constants.UNKNOWN_STRING);
        return sessionLocator;
    }

    /**
     * The trimmed text of the field, empty if it is missing. Of a field with several values (the
     * occurrences of an MU or PE field, passed as a list), the first value that is not empty.
     */
    private static String text(final Map<String, Object> section, final String key) {
        return text(section.get(key));
    }

    private static String text(final Object value) {
        if (value instanceof Iterable<?> values) {
            for (final Object element : values) {
                final String text = text(element);
                if (!text.isEmpty()) {
                    return text;
                }
            }
            return Constants.UNKNOWN_STRING;
        }
        return value == null ? Constants.UNKNOWN_STRING : value.toString().trim();
    }

    /**
     * The text for a log message, with every control character (line breaks included) and the Unicode
     * line and paragraph separators written as a backslash, {@code u} and four hex digits: text from an AUD message must not start a
     * line of its own in the log, which could pass for a log entry of Logstash.
     */
    static String printable(final Object value) {
        if (value == null) {
            return null;
        }
        final String text = value.toString();
        final StringBuilder printable = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                printable.append(String.format("\\u%04x", (int) c));
            } else {
                printable.append(c);
            }
        }
        return printable.toString();
    }

    /** The first of the texts that is not empty. */
    private static String firstText(final String... texts) {
        return text(Arrays.asList(texts));
    }

    /**
     * The whole number of the field, as number or as text; 0 if it is missing, no number, has a
     * fraction (like 1.5) or does not fit a long. A number and its text give the same result: 12.0 and
     * {@code "12.0"} are 12, 1.5 and {@code "1.5"} are 0.
     */
    private static long number(final Map<String, Object> section, final String key) {
        final Object value = section.get(key);
        if (!(value instanceof Number || value instanceof String)) {
            return 0;
        }
        try {
            return new BigDecimal(value.toString().trim()).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return 0;
        }
    }

    /**
     * The Guardium time of an ISO time: without zone, like {@code 2026-11-12T10:27:38.523921}, as UTC
     * (the time of AUD); with a zone or offset, like {@code 2026-11-12T10:27:38Z} or
     * {@code 2026-11-12T11:27:38+01:00}, in that zone, with its offset from GMT in minutes.
     * {@code null} if the text is empty or no such time. Microseconds are cut off.
     */
    private static Time parseTime(final String isoTime) {
        if (isoTime.isEmpty()) {
            return null;
        }
        try {
            return new Time(LocalDateTime.parse(isoTime).toInstant(ZoneOffset.UTC).toEpochMilli(), 0, 0);
        } catch (DateTimeParseException e) {
            // not a time without zone: maybe one with a zone
        }
        try {
            final ZonedDateTime time = ZonedDateTime.parse(isoTime);
            return new Time(time.toInstant().toEpochMilli(), time.getOffset().getTotalSeconds() / 60, 0);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The sections of one audited command; a missing section is empty. */
    private static final class Command {
        private final Map<String, Object> audit;
        private final Map<String, Object> source;
        private final Map<String, Object> general;
        private final Map<String, Object> request;
        private final Map<String, Object> client;
        private final Map<String, Object> clientLuw;
        private final Map<String, Object> buffers;

        Command(final Map<String, Object> audit) {
            this.audit = audit;
            this.source = section(Constants.SECTION_SOURCE);
            this.general = section(Constants.SECTION_GENERAL);
            this.request = section(Constants.SECTION_REQUEST);
            this.client = section(Constants.SECTION_CLIENT);
            this.clientLuw = section(Constants.SECTION_CLIENT_LUW);
            this.buffers = section(Constants.SECTION_BUFFERS);
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> section(final String key) {
            return audit.get(key) instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
        }

        /**
         * The time of the command (TIMESTAMP, UTC), else the commit time of its transaction, else the
         * current time.
         */
        Time time() {
            final String timestamp = text(general, Constants.GENERAL_TIMESTAMP);
            Time time = parseTime(timestamp);
            if (time == null) {
                time = parseTime(text(source, Constants.SOURCE_COMMIT_TIME));
            }
            if (time == null) {
                logger.warn("Audited command without valid time (TIMESTAMP '{}'), current time is used",
                        printable(timestamp));
                time = new Time(System.currentTimeMillis(), 0, 0);
            }
            return time;
        }

        /**
         * The accessor: who ran the command, from where and with which program.
         *
         * <ul>
         * <li>{@code dbUser}: {@code client.NATUID}, else {@code client.SECUID}, else
         * {@code clientLuw.USERID}</li>
         * <li>{@code serverHostName}: {@code client.LPARNAME}</li>
         * <li>{@code sourceProgram}: {@code client.NATPROG}, else {@code clientLuw.PROGRAM-NAME}</li>
         * <li>{@code clientHostName}: {@code clientLuw.HOST-NAME}, else {@code clientLuw.MACHINE-NAME}</li>
         * <li>{@code clientOs}: {@code clientLuw.OPERATING-SYSTEM-NAME}; {@code osUser}:
         * {@code clientLuw.USERID}</li>
         * <li>{@code serviceName}: {@code source.sender}</li>
         * <li>{@code dbProtocol} {@value Constants#DATA_PROTOCOL_STRING}, {@code serverType}
         * {@value Constants#SERVER_TYPE_STRING}, language {@code FREE_TEXT} and data type
         * {@code CONSTRUCT}: Guardium does not parse the command</li>
         * </ul>
         *
         * The other fields of the accessor are empty.
         */
        Accessor accessor() {
            final Accessor accessor = new Accessor();
            accessor.setDbProtocol(Constants.DATA_PROTOCOL_STRING);
            accessor.setServerType(Constants.SERVER_TYPE_STRING);

            accessor.setDbUser(firstText(text(client, Constants.ACCESSOR_DB_USER),
                    text(client, Constants.ACCESSOR_SECURITY_USER), text(clientLuw, Constants.LUW_USER_ID)));
            accessor.setServerHostName(text(client, Constants.ACCESSOR_SERVER_HOST_NAME));
            accessor.setSourceProgram(firstText(text(client, Constants.ACCESSOR_SOURCE_PROGRAM),
                    text(clientLuw, Constants.LUW_PROGRAM_NAME)));
            accessor.setLanguage(Accessor.LANGUAGE_FREE_TEXT_STRING);
            accessor.setDataType(Accessor.DATA_TYPE_GUARDIUM_SHOULD_NOT_PARSE_SQL);

            accessor.setClientHostName(firstText(text(clientLuw, Constants.LUW_HOST_NAME),
                    text(clientLuw, Constants.LUW_MACHINE_NAME)));
            accessor.setClientOs(text(clientLuw, Constants.LUW_OPERATING_SYSTEM_NAME));
            accessor.setOsUser(text(clientLuw, Constants.LUW_USER_ID));
            accessor.setServiceName(text(source, Constants.SOURCE_SENDER));

            accessor.setClient_mac(Constants.UNKNOWN_STRING);
            accessor.setCommProtocol(Constants.UNKNOWN_STRING);
            accessor.setDbProtocolVersion(Constants.UNKNOWN_STRING);
            accessor.setServerDescription(Constants.UNKNOWN_STRING);
            accessor.setServerOs(Constants.UNKNOWN_STRING);
            return accessor;
        }

        /**
         * The command code ({@code request.CMDCODE}), else the command type ({@code general.COMMAND-TYPE}),
         * else {@value Constants#UNKNOWN_VERB}.
         */
        String verb() {
            return firstText(text(request, Constants.ACBX_CMD_CODE), text(general, Constants.GENERAL_COMMAND_TYPE),
                    Constants.UNKNOWN_VERB);
        }

        /**
         * The data: one sentence with the command code ({@code request.CMDCODE}, else
         * {@code general.COMMAND-TYPE}, else {@value Constants#UNKNOWN_VERB}) as verb, the file ({@code source.fileName}, type {@code FILE})
         * as object and the fields of the format buffer ({@code buffers.FORMATBUFFER}) as fields.
         */
        Data data() {
            final Sentence sentence = new Sentence(verb());
            final String fileName = text(source, Constants.SOURCE_FILE_NAME);
            if (!fileName.isEmpty()) {
                final SentenceObject file = new SentenceObject(fileName);
                file.setType("FILE");
                sentence.getObjects().add(file);
            }
            final String formatBuffer = text(buffers, Constants.BUFFER_FORMAT_BUFFER);
            if (!formatBuffer.isEmpty()) {
                sentence.setFields(fieldNames(formatBuffer));
            }
            final Construct construct = new Construct();
            construct.sentences.add(sentence);
            final Data data = new Data();
            data.setConstruct(construct);
            return data;
        }

        /**
         * Returns the fields of a format buffer like {@code AA,8,A,AE,20,A,AIC,2,B,AI1-N.} in their
         * order, with the long name from the GFFT where it has one.
         *
         * <p>
         * Lengths start with a digit, formats are a single letter, literals are quoted and edit masks
         * ({@code E1} to {@code E15}) follow a format. Of a field range like {@code AA-AC}, only the
         * first and the last field are known: the order of the fields in the GFFT is not passed on.
         */
        private ArrayList<String> fieldNames(final String fb) {
            final Map<String, Object> longNames = section(Constants.SECTION_FILE_FIELDS);
            final LinkedHashSet<String> names = new LinkedHashSet<>();
            final List<String> tokens = split(fb);
            boolean afterFormat = false;
            for (int i = 0; i < tokens.size(); i++) {
                final String token = tokens.get(i);
                final boolean format = token.length() == 1 && Character.isLetter(token.charAt(0));
                if (afterFormat && isEditMask(token, i + 1 < tokens.size() ? tokens.get(i + 1) : "", longNames)) {
                    afterFormat = false;
                    continue;
                }
                afterFormat = format;
                final Matcher range = FIELD_RANGE.matcher(token);
                if (range.matches()) {
                    names.add(longName(longNames, range.group(1)));
                    names.add(longName(longNames, range.group(2)));
                } else if (token.length() >= 2 && Character.isLetter(token.charAt(0))
                        && Character.isLetterOrDigit(token.charAt(1))) {
                    names.add(longName(longNames, token.substring(0, 2)));
                }
            }
            return new ArrayList<>(names);
        }

        /**
         * The trimmed elements of the format buffer, split at the commas outside of literals: a literal like
         * {@code 'x,AB'} is one element. A quote within a literal is doubled ({@code ''}), so it ends
         * and starts the literal again.
         *
         * <p>
         * The buffer ends at the first period outside of a literal: AUD may pass on the whole buffer area,
         * with old content after the period. A period after a length and before a digit is part of a
         * length like {@code 7.2} and does not end it; after a field like {@code AB1} it does.
         */
        private static List<String> split(final String buffer) {
            final List<String> tokens = new ArrayList<>();
            boolean literal = false;
            int start = 0;
            for (int i = 0; i < buffer.length(); i++) {
                final char c = buffer.charAt(i);
                if (c == '\'') {
                    literal = !literal;
                } else if (c == ',' && !literal) {
                    tokens.add(buffer.substring(start, i).trim());
                    start = i + 1;
                } else if (c == '.' && !literal && !(buffer.substring(start, i).trim().matches("\\d+")
                        && i + 1 < buffer.length() && Character.isDigit(buffer.charAt(i + 1)))) {
                    tokens.add(buffer.substring(start, i).trim());
                    return tokens;
                }
            }
            tokens.add(buffer.substring(start).trim());
            return tokens;
        }

        /**
         * Whether the token after a format is an edit mask. {@code E1} to {@code E15} are field names as
         * well: a field it is if it is a field of the file ({@code fileFields} has every field, also one
         * without a long name), or if a length follows, which an edit mask never has.
         */
        private static boolean isEditMask(final String token, final String next, final Map<String, Object> longNames) {
            return EDIT_MASK.matcher(token).matches() && !longNames.containsKey(token)
                    && !LENGTH.matcher(next).matches();
        }

        /** The long name of the field from the GFFT, else its short name. */
        private static String longName(final Map<String, Object> longNames, final String shortName) {
            final Object longName = longNames.get(shortName);
            return longName != null ? longName.toString() : shortName;
        }
    }
}
