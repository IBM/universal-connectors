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
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.softwareag.adabas.replicatorparser.message.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.softwareag.adabas.collector.sdk.DataObject;
import com.softwareag.adabas.replicatorparser.URBParser;
import com.softwareag.adabas.replicatorparser.metadata.GfftFieldMetadata;
import com.softwareag.adabas.replicatorparser.metadata.GfftMetadata;
import com.softwareag.adabas.replicatorparser.metadata.MetadataRepository;
import com.softwareag.adabas.replicatorparser.parser.FieldValueState;
import com.softwareag.adabas.replicatorparser.parser.GfftMetadataParser;
import com.softwareag.adabas.replicatorparser.parser.MUFieldValue;
import com.softwareag.adabas.replicatorparser.parser.PEFieldValue;
import com.softwareag.adabas.replicatorparser.parser.ParsedField;
import com.softwareag.adabas.replicatorparser.parser.ParsedFieldValues;
import com.softwareag.adabas.replicatorparser.parser.PayloadContext;
import com.softwareag.adabas.replicatorparser.parser.URBDPayloadParser;
import com.softwareag.adabas.replicatorparser.pojo.URBH;
import com.softwareag.adabas.replicatorparser.pojo.URBR;
import com.softwareag.adabas.replicatorparser.pojo.URBS;
import com.softwareag.adabas.replicatorparser.pojo.URBT;

/**
 * Parses the messages of the Adabas Auditing Server (AUD, URB format of the Event Replicator) with
 * the replication-binary-parser (version 3.1.0 or later) and maps them to {@link DataObject}s, one
 * per audited command, as the input did with the former UABI format.
 *
 * <p>
 * AUD sends the GFFT of a file in front of its audit records. The fields of the auditing server have
 * lower case short names, the first letter tells the section; the fields of the audited file have
 * upper case short names. One audited command is a base record ({@code SUB-TYPE} 0), followed by a
 * record for each part that the base record has as indirect ({@code I}): 1 the data, 2 the before
 * image, 3 the buffers. The mapper joins these records into one object:
 *
 * <pre>
 * source     where the command comes from: sender, message, transaction, database, file
 * general    section a, e.g. SUB-TYPE, COMMAND-TYPE, TIMESTAMP (ISO time, UTC)
 * request    section b, e.g. CMDCODE, CMDID, RSPCODE, ISN
 * client     section c, e.g. NATUID, SECUID, NATPROG, TPUSERID
 * clientLuw  section d, e.g. USERID, HOST-NAME, PROGRAM-NAME
 * buffers    section e, e.g. FORMATBUFFER
 * other      fields of the auditing server with other short names
 * data       fields of the audited file (data image)
 * before     fields of the audited file (before image)
 * fileFields long name of each field of the audited file by its short name, from the GFFT
 * </pre>
 *
 * A base record says with {@code DA-STATUS}, {@code BI-STATUS} and {@code FB-STATUS} {@code I}
 * which of these records follow. AUD may send them in the next message, which continues the
 * transaction: a command that lacks some of them at the end of a message is kept back and passed on
 * with the next message, completed by its records there. It is passed on as it is if the next message
 * does not continue its transaction, and with {@link #flush()} when the input stops.
 *
 * <p>
 * Further objects: {@code status} for a status element of the Event Replicator, {@code notParsed}
 * with the reason for a record whose payload cannot be parsed (for example, without GFFT, or not
 * matching its GFFT), and records of other sources (no lower case short names) with their fields
 * under {@code data} or {@code before}. Each object also has {@code source}; its name is the sender
 * of the message, or {@value AdabasAuditingInput#EVENT_FIELD} if the message has none.
 *
 * <p>
 * Field names are the long names of the GFFT, or the short name where there is none. Values are
 * text, numbers, lists (MU, PE) or {@code null} (SQL null); binary values that are no number are hex
 * text, dates and times ISO text. Empty and blank fields and fields without a value of their own
 * are left out (occurrences of MU and PE fields are kept, so that their positions stay).
 *
 * <p>
 * Not thread safe: the URB parser keeps state across messages (GFFT, continued transactions). One
 * mapper must therefore get the messages in the order AUD sent them.
 */
public class AuditMapper {

    private static final Logger logger = LogManager.getLogger(AuditMapper.class);

    /** Key of the section with where the command comes from: sender, message, transaction, file. */
    public static final String SOURCE = "source";
    /** Key of the section of the audit fields {@code a..}, e.g. {@code SUB-TYPE}, {@code TIMESTAMP}. */
    public static final String GENERAL = "general";
    /** Key of the section of the audit fields {@code b..} (former ACBX), e.g. {@code CMDCODE}. */
    public static final String REQUEST = "request";
    /** Key of the section of the audit fields {@code c..} (former CLNT), e.g. {@code NATUID}. */
    public static final String CLIENT = "client";
    /** Key of the section of the audit fields {@code d..}, e.g. {@code USERID}, {@code HOST-NAME}. */
    public static final String CLIENT_LUW = "clientLuw";
    /** Key of the section of the audit fields {@code e..} (former FBUF), e.g. {@code FORMATBUFFER}. */
    public static final String BUFFERS = "buffers";
    /** Key of the section of the audit fields with other short names. */
    public static final String OTHER = "other";
    /** Key of the fields of the audited file, data image. */
    public static final String DATA = "data";
    /** Key of the fields of the audited file, before image. */
    public static final String BEFORE = "before";
    /** Key of the long names of the fields of the audited file by their short names, from the GFFT. */
    public static final String FILE_FIELDS = "fileFields";
    /** Key of a status element of the Event Replicator. */
    public static final String STATUS = "status";
    /** Key of the reason why the payload of a record cannot be parsed. */
    public static final String NOT_PARSED = "notParsed";

    static final String SUB_TYPE = "SUB-TYPE";
    static final String DA_STATUS = "DA-STATUS";
    static final String BI_STATUS = "BI-STATUS";
    static final String FB_STATUS = "FB-STATUS";
    static final String TIMESTAMP = "TIMESTAMP";
    static final int SUB_TYPE_BASE = 0;
    static final int SUB_TYPE_DATA = 1;
    static final int SUB_TYPE_BEFORE = 2;
    static final int SUB_TYPE_BUFFERS = 3;

    private static final String DIRECT = "D";
    private static final String INDIRECT = "I";
    static final LocalDateTime STCK_EPOCH = LocalDateTime.of(1900, 1, 1, 0, 0);
    private static final String NO_TIME = STCK_EPOCH.toString();

    private final URBParser<ParsedFieldValues> urbParser;
    private final AuditPayloadParser payloadParser = new AuditPayloadParser();
    private Continuity lastContinuity = Continuity.NONE;
    /**
     * The last command of the message before that lacks records of its sub-types, which the next
     * message may bring; not passed on yet.
     */
    private Command pending;

    /**
     * How a message changes what the URB parser keeps for the next message: the last transaction
     * begin (URBT) and record (URBR), which a continued transaction (URBC) in a later message needs.
     */
    enum Continuity {
        /** No transaction, or the message cannot be read: the parser keeps what it had. */
        NONE,
        /** The first transaction of the message begins in it: the message needs nothing before it. */
        BEGINS,
        /**
         * The first transaction continues one of a message before, which the parser must know; or the
         * message has no transaction but passed on the command kept back from the message before.
         */
        CONTINUES
    }

    /**
     * Creates a mapper with a URB parser of its own.
     *
     * @param metadataRepository where the GFFTs that AUD sends are kept, in memory or in files
     */
    public AuditMapper(final MetadataRepository metadataRepository) {
        this.urbParser = new URBParser<>(metadataRepository, payloadParser);
    }

    /**
     * Parses one Broker message and maps it. A message with only a GFFT gives no object.
     *
     * <p>
     * A command that lacks records of its sub-types at the end of the message is kept back for the
     * next message (see the class description); a command kept back from the message before comes
     * first, completed by the records of this message that continue its transaction.
     *
     * <p>
     * A record whose payload cannot be parsed does not fail the message: it gives an object with
     * {@code notParsed}, the other records of the message are mapped (parser 3.1.0). A message whose
     * URB elements cannot be read, for example one that is cut off, fails as a whole; nothing of it is
     * left in the parser, so the next message is parsed on its own, with the GFFTs and the last
     * transaction begin still known.
     *
     * @param message the Broker message, one or more URB messages of AUD
     * @return the objects of the message, in the order of its records
     * @throws RuntimeException if the URB elements of the message cannot be read
     */
    public List<DataObject> map(final byte[] message) {
        lastContinuity = Continuity.NONE;
        payloadParser.fullGfft.clear();
        final List<URBMessage<ParsedFieldValues>> messages = urbParser.parse(message);
        lastContinuity = continuity(messages);
        final boolean hadPending = pending != null;
        final List<DataObject> objects = new ArrayList<>();
        for (final URBMessage<ParsedFieldValues> urbMessage : messages) {
            final URBH header = urbMessage.getHeader().orElse(null);
            for (final URBMessagePart part : urbMessage.getMessageParts()) {
                if (part instanceof URBTransaction<?> transaction) {
                    @SuppressWarnings("unchecked")
                    final URBTransaction<ParsedFieldValues> parsed = (URBTransaction<ParsedFieldValues>) transaction;
                    mapTransaction(header, parsed, objects);
                } else if (part instanceof URBStatus status) {
                    resumePending(null, objects);
                    objects.add(mapStatus(header, status.getStatus()));
                }
                // a GFFT (URBF) is already in the metadata repository
            }
        }
        if (lastContinuity == Continuity.NONE && hadPending && pending == null) {
            // a status element passed on the command kept back: a new parser must see this message too,
            // or it would keep the command back again and pass it on a second time
            lastContinuity = Continuity.CONTINUES;
        }
        return objects;
    }

    /**
     * Returns the command kept back for the next message, if any, and forgets it; for the end of the
     * stream, when no message follows that could complete it.
     *
     * @return the object of the command kept back, or none
     */
    public List<DataObject> flush() {
        final List<DataObject> objects = new ArrayList<>(1);
        resumePending(null, objects);
        return objects;
    }

    /** Whether a command is kept back for the next message. */
    boolean hasPending() {
        return pending != null;
    }

    /**
     * Adds the command kept back to the objects and returns it if the transaction of the message
     * continues its transaction, so that the records that follow complete it; otherwise it is passed on as it is.
     */
    private Command resumePending(final URBTransaction<ParsedFieldValues> transaction, final List<DataObject> objects) {
        final Command command = pending;
        if (command == null) {
            return null;
        }
        pending = null;
        objects.add(command.object);
        if (transaction != null && transaction.isContinued()
                && isSameTransaction(command.begin, transaction.getTransactionBegin())) {
            return command;
        }
        logger.debug("Command passed on without the records of sub-types {}: its transaction is not continued",
                command.expected);
        return null;
    }

    /** How the message last given to {@link #map} changed the state of the parser. */
    Continuity lastContinuity() {
        return lastContinuity;
    }

    private static Continuity continuity(final List<URBMessage<ParsedFieldValues>> messages) {
        for (final URBMessage<ParsedFieldValues> urbMessage : messages) {
            for (final URBMessagePart part : urbMessage.getMessageParts()) {
                if (part instanceof URBTransaction<?> transaction) {
                    return transaction.isContinued() ? Continuity.CONTINUES : Continuity.BEGINS;
                }
            }
        }
        return Continuity.NONE;
    }

    /**
     * Parses the URBD payloads with the GFFT, and an AUD record without data image with the fields of
     * the auditing server only.
     *
     * <p>
     * Workaround: for a command without data and before image ({@code DA-STATUS} and {@code BI-STATUS}
     * not {@code D}) AUD writes the fields of the file in a layout that does not follow the GFFT (one
     * occurrence of every MU and PE field, packed zeros in unpacked fields). The parser cannot read
     * past them and reports the record as not parsed, so the command would lose its audit fields.
     * These records carry no data of the file, so only the fields of the auditing server are parsed,
     * which come first. A record that has an image, or that fails for another reason, keeps the
     * original error and is reported as not parsed.
     */
    static final class AuditPayloadParser implements URBDPayloadParser<ParsedFieldValues> {
        private final GfftMetadataParser parser = new GfftMetadataParser();
        /**
         * The full GFFT of the values parsed with the fields of the auditing server only, so that the
         * long names of the file fields are still passed on; cleared for every message.
         */
        final Map<ParsedFieldValues, GfftMetadata> fullGfft = new IdentityHashMap<>();

        @Override
        public ParsedFieldValues parse(final byte[] payload, final PayloadContext context) {
            try {
                return parser.parse(payload, context);
            } catch (IllegalStateException e) {
                final GfftMetadata gfft = context.metadata();
                final List<GfftFieldMetadata> auditFields = gfft.getFields().stream()
                        .filter(field -> isAuditField(field.getFieldShortName())).toList();
                if (auditFields.isEmpty() || auditFields.size() == gfft.getFields().size()) {
                    throw e;
                }
                final GfftMetadata auditGfft = GfftMetadata.builder().dbId(gfft.getDbId())
                        .fileNumber(gfft.getFileNumber()).globalFormatId(gfft.getGlobalFormatId())
                        .fileName(gfft.getFileName()).creationOrRefreshDate(gfft.getCreationOrRefreshDate())
                        .flags(gfft.getFlags()).subscription(gfft.getSubscription()).fields(auditFields).build();
                final ParsedFieldValues values;
                try {
                    values = parser.parse(payload, new PayloadContext(auditGfft, context.encoding()));
                } catch (RuntimeException retry) {
                    e.addSuppressed(retry);
                    throw e;
                }
                if (isDirect(value(values, DA_STATUS)) || isDirect(value(values, BI_STATUS))) {
                    throw e; // the record has data of the file, which would be lost
                }
                logger.debug("AUD record of {} without data image parsed without the fields of the file: {}",
                        printable(trim(gfft.getFileName())), printable(e.getMessage()));
                fullGfft.put(values, gfft);
                return values;
            }
        }

        private static Object value(final ParsedFieldValues values, final String longName) {
            for (final ParsedField field : values.getFields()) {
                if (longName.equals(trim(field.getMetadata().getFieldLongName()))) {
                    return field.getValue();
                }
            }
            return null;
        }
    }

    /** Whether a DA-STATUS or BI-STATUS says that the image is in the record ({@code D}). */
    static boolean isDirect(final Object status) {
        return DIRECT.equals(trim(text(status)));
    }

    /**
     * Whether both transaction begins are the ones of the same transaction: the same subscription,
     * database and transaction sequence number.
     */
    static boolean isSameTransaction(final URBT begin, final URBT other) {
        if (begin == null || other == null) {
            return begin == other;
        }
        return begin.getTransactionSequenceNumber() == other.getTransactionSequenceNumber()
                && begin.getAdabasDatabaseID() == other.getAdabasDatabaseID()
                && Objects.equals(trim(begin.getSubscriptionName()), trim(other.getSubscriptionName()));
    }

    /** Whether a DA-STATUS, BI-STATUS or FB-STATUS says that the part is in a record that follows ({@code I}). */
    static boolean isIndirect(final Object status) {
        return INDIRECT.equals(trim(text(status)));
    }

    private static boolean isAuditField(final String shortName) {
        final String name = nonEmpty(shortName);
        return name != null && Character.isLowerCase(name.charAt(0));
    }

    /**
     * Maps the records of one transaction. A base record starts the object of a command, the records
     * of its sub-types that follow are added to it; a record that is not parsed or of another source
     * ends the command. A command kept back from the message before is continued, if the transaction
     * is its transaction; the last command, if it lacks records of its sub-types, is kept back for the
     * next message.
     */
    private void mapTransaction(final URBH header, final URBTransaction<ParsedFieldValues> transaction,
            final List<DataObject> objects) {
        final URBT begin = transaction.getTransactionBegin();
        Command command = resumePending(transaction, objects);
        for (final URBRecordData<ParsedFieldValues> recordData : transaction.getRecordDataList()) {
            final URBR urbr = recordData.getRecordHeader();
            for (final URBDataElement<ParsedFieldValues> element : recordData.getDataElements()) {
                final ParsedFieldValues values = element.getParseResult().orElse(null);
                if (values == null) {
                    final DataObject object = newObject(header, source(header, begin, urbr, null));
                    object.put(NOT_PARSED, element.getNotParsed().map(PayloadNotParsed::reason).orElse("unknown reason"));
                    objects.add(object);
                    command = null; // it may be the base record of the records that follow
                    continue;
                }
                final Fields fields = new Fields(values);
                final GfftMetadata fullGfft = payloadParser.fullGfft.remove(values);
                if (fullGfft != null) {
                    fields.addFileFieldNames(fullGfft);
                }
                if (!fields.isAudit()) {
                    objects.add(mapOtherRecord(header, begin, urbr, element, fields));
                    command = null;
                    continue;
                }
                // a record without SUB-TYPE cannot be assigned to the command before it: a command of its own
                final Object subTypeValue = fields.general.getList().get(SUB_TYPE);
                final long subType = subTypeValue instanceof Number n ? n.longValue() : SUB_TYPE_BASE;
                if (subType == SUB_TYPE_BASE || command == null) {
                    command = new Command(newObject(header, source(header, begin, urbr, values.getGfftMetadata())),
                            begin);
                    command.object.put(FILE_FIELDS, fields.fileFieldNames);
                    objects.add(command.object);
                }
                command.add(subType, fields);
            }
        }
        if (command != null && !command.expected.isEmpty()) {
            // the last object: a record that is no part of the command would have ended it
            objects.removeLast();
            pending = command;
        }
    }

    /** The object of one audited command, filled by its base record and the records that follow. */
    private static final class Command {
        private final DataObject object;
        private final URBT begin;
        /** The sub-types whose records the base record announces and that did not come yet. */
        private final Set<Long> expected = new HashSet<>();

        Command(final DataObject object, final URBT begin) {
            this.object = object;
            this.begin = begin;
        }

        void add(final long subType, final Fields fields) {
            expected.remove(subType);
            if (subType == SUB_TYPE_BASE) {
                final Map<String, Object> general = fields.general.getList();
                expectIfIndirect(general.get(DA_STATUS), SUB_TYPE_DATA);
                expectIfIndirect(general.get(BI_STATUS), SUB_TYPE_BEFORE);
                expectIfIndirect(general.get(FB_STATUS), SUB_TYPE_BUFFERS);
                putSection(GENERAL, fields.general);
                putSection(REQUEST, fields.request);
                putSection(CLIENT, fields.client);
                putSection(CLIENT_LUW, fields.clientLuw);
                putSection(BUFFERS, fields.buffers);
                putSection(OTHER, fields.other);
                if (isDirect(general.get(DA_STATUS))) {
                    putSection(DATA, fields.file);
                }
                if (isDirect(general.get(BI_STATUS))) {
                    putSection(BEFORE, fields.file);
                }
            } else if (subType == SUB_TYPE_DATA) {
                putSection(DATA, fields.file);
            } else if (subType == SUB_TYPE_BEFORE) {
                putSection(BEFORE, fields.file);
            } else if (subType == SUB_TYPE_BUFFERS) {
                putSection(BUFFERS, fields.buffers);
            } else {
                putSection(OTHER, fields.other);
            }
        }

        private void expectIfIndirect(final Object status, final long subType) {
            if (isIndirect(status)) {
                expected.add(subType);
            }
        }

        /**
         * Adds the fields to the section; a field the section has already keeps its value. The section
         * is a copy, so that the same fields under data and before stay apart.
         */
        private void putSection(final String key, final DataObject fields) {
            if (fields.getList().isEmpty()) {
                return;
            }
            if (!(object.getList().get(key) instanceof DataObject)) {
                object.put(key, new DataObject(key));
            }
            final DataObject section = (DataObject) object.getList().get(key);
            fields.getList().forEach((name, value) -> section.getList().putIfAbsent(name, value));
        }
    }

    /** A record that is no AUD record: all fields under the key of its image. */
    private static DataObject mapOtherRecord(final URBH header, final URBT begin, final URBR urbr,
            final URBDataElement<ParsedFieldValues> element, final Fields fields) {
        final DataObject source = source(header, begin, urbr, fields.values.getGfftMetadata());
        if (urbr != null) {
            source.put("updateType", urbr.getUpdateType() != null ? urbr.getUpdateType().name() : null);
            source.put("isn", urbr.getOriginalAdabasISN());
        }
        final DataObject object = newObject(header, source);
        final Object dataType = element.getData().getDataType();
        object.put(dataType != null && dataType.toString().startsWith("BEFORE") ? BEFORE : DATA, fields.file);
        return object;
    }

    private static DataObject mapStatus(final URBH header, final URBS urbs) {
        final DataObject object = newObject(header, source(header));
        final DataObject status = new DataObject(STATUS);
        if (urbs != null) {
            putIfSet(status, "requestType", text(urbs.getRequestType()));
            putIfSet(status, "responseCode", urbs.getRequestResponseCode());
            putIfSet(status, "subCode", urbs.getRequestSubCode());
            putIfSet(status, "errorInformation", trim(urbs.getErrorInformation()));
            putIfSet(status, "statusInformation", trim(urbs.getReptorStatusInformation()));
            putIfSet(status, "subscription", trim(urbs.getSubscriptionName()));
            putIfSet(status, "databaseId", urbs.getDatabaseID());
            putIfSet(status, "fileNumber", urbs.getFileNumber());
            putIfSet(status, "created", text(urbs.getStatusElementCreationDate()));
        }
        object.put(STATUS, status);
        return object;
    }

    /** A new object, named after the sender of the message, with its source. */
    private static DataObject newObject(final URBH header, final DataObject source) {
        final DataObject object = new DataObject(name(header));
        object.put(SOURCE, source);
        return object;
    }

    private static DataObject source(final URBH header) {
        final DataObject source = new DataObject(SOURCE);
        if (header != null) {
            putIfSet(source, "sender", trim(header.getSenderName()));
            putIfSet(source, "messageSequenceNumber", header.getMessageSequenceNumber());
            putIfSet(source, "messageTime", text(header.getTimeMessageSent()));
        }
        return source;
    }

    private static DataObject source(final URBH header, final URBT begin, final URBR urbr, final GfftMetadata gfft) {
        final DataObject source = source(header);
        if (begin != null) { // never null with parser 3.1.0, which requires the URBT of a transaction
            putIfSet(source, "subscription", trim(begin.getSubscriptionName()));
            putIfSet(source, "transactionSequenceNumber", begin.getTransactionSequenceNumber());
            putIfSet(source, "commitTime", text(begin.getTransactionCommitTime()));
            putIfSet(source, "databaseId", begin.getAdabasDatabaseID());
            putIfSet(source, "nucleusId", begin.getAdabasNucleusID());
        }
        if (urbr != null) {
            putIfSet(source, "fileNumber", urbr.getOriginalAdabasFileNumber());
        }
        if (gfft != null) {
            putIfSet(source, "fileName", trim(gfft.getFileName()));
            putIfSet(source, "globalFormatId", trim(gfft.getGlobalFormatId()));
        }
        return source;
    }

    /** The fields of one parsed record, split into the sections of the auditing server and the file fields. */
    private static final class Fields {
        private final ParsedFieldValues values;
        private final DataObject general = new DataObject(GENERAL);
        private final DataObject request = new DataObject(REQUEST);
        private final DataObject client = new DataObject(CLIENT);
        private final DataObject clientLuw = new DataObject(CLIENT_LUW);
        private final DataObject buffers = new DataObject(BUFFERS);
        private final DataObject other = new DataObject(OTHER);
        private final DataObject file = new DataObject(DATA);
        private final DataObject fileFieldNames = new DataObject(FILE_FIELDS);
        private boolean audit;

        Fields(final ParsedFieldValues values) {
            this.values = values;
            for (final ParsedField field : values.getFields()) {
                final GfftFieldMetadata metadata = field.getMetadata();
                final String shortName = nonEmpty(metadata.getFieldShortName());
                if (shortName == null || field.isNullIndicator()) {
                    continue;
                }
                final boolean auditField = isAuditField(shortName);
                audit |= auditField;
                final String name = name(metadata);
                if (!auditField) {
                    fileFieldNames.put(shortName, name); // also without a long name: the filter needs every field
                }
                if (field.getState() == FieldValueState.EMPTY || field.getState() == FieldValueState.NOT_A_VALUE) {
                    continue;
                }
                final Object value = value(field, name, auditField);
                if ("".equals(value)) {
                    continue; // blank alphanumeric field
                }
                final DataObject section = auditField ? section(shortName.charAt(0)) : file;
                section.getList().putIfAbsent(name, value);
            }
        }

        boolean isAudit() {
            return audit;
        }

        /**
         * Adds the names of the file fields of the GFFT, for a record parsed with the fields of the
         * auditing server only: the filter needs every field of the file.
         */
        void addFileFieldNames(final GfftMetadata gfft) {
            for (final GfftFieldMetadata metadata : gfft.getFields()) {
                final String shortName = nonEmpty(metadata.getFieldShortName());
                if (shortName != null && !metadata.isNullIndicator() && !isAuditField(shortName)) {
                    fileFieldNames.getList().putIfAbsent(shortName, name(metadata));
                }
            }
        }

        private DataObject section(final char letter) {
            return switch (letter) {
                case 'a' -> general;
                case 'b' -> request;
                case 'c' -> client;
                case 'd' -> clientLuw;
                case 'e' -> buffers;
                default -> other;
            };
        }
    }

    /** The value of the field; the {@code TIMESTAMP} of the auditing server as ISO time. */
    private static Object value(final ParsedField field, final String name, final boolean auditField) {
        if (field.getState() == FieldValueState.SQL_NULL) {
            return null;
        }
        if (auditField && TIMESTAMP.equals(name)) {
            final String time = stckToTime(field.getValue());
            if (time != null) {
                return time;
            }
        }
        return value(field, field.getValue());
    }

    static Object value(final ParsedField field, final Object value) {
        if (value == null || value instanceof String || value instanceof Long || value instanceof Boolean
                || value instanceof BigDecimal) {
            return value;
        }
        if (value instanceof byte[] bytes) {
            return HexFormat.of().formatHex(bytes);
        }
        if (value instanceof BigInteger integer) {
            return integer.bitLength() < Long.SIZE ? (Object) integer.longValue() : integer.toString();
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        if (value instanceof Float || value instanceof Double) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof List<?> occurrences) {
            final ArrayList<Object> list = new ArrayList<>(occurrences.size());
            for (final Object occurrence : occurrences) {
                if (occurrence instanceof PEFieldValue(int rangeNumber, Object value1)) {
                    list.add(field.isSqlNull(rangeNumber) ? null : value(field, value1));
                } else if (occurrence instanceof MUFieldValue mu) {
                    list.add(value(field, mu.value()));
                } else {
                    list.add(value(field, occurrence));
                }
            }
            return list;
        }
        // dates and times; anything else as text, a Logstash event takes no other types
        return value.toString();
    }

    /**
     * The time of an IBM store clock value (bit 51 is one microsecond since 1900-01-01) as ISO text,
     * or {@code null} if it is none or 0.
     */
    static String stckToTime(final Object value) {
        long stck;
        switch (value) {
            case byte[] bytes when bytes.length == 8 -> stck = ByteBuffer.wrap(bytes).getLong();
            case BigInteger integer when integer.bitLength() <= Long.SIZE -> stck = integer.longValue();
            case Long number -> stck = number;
            case null, default -> {
                return null;
            }
        }
        return stck == 0 ? null : STCK_EPOCH.plus(stck >>> 12, ChronoUnit.MICROS).toString();
    }

    private static String name(final GfftFieldMetadata metadata) {
        final String longName = nonEmpty(metadata.getFieldLongName());
        return longName != null ? longName : trim(metadata.getFieldShortName());
    }

    private static String name(final URBH header) {
        final String sender = header != null ? nonEmpty(header.getSenderName()) : null;
        return sender != null ? sender : AdabasAuditingInput.EVENT_FIELD;
    }

    private static void putIfSet(final DataObject object, final String key, final Object value) {
        // a time of 1900-01-01 00:00 is a store clock value of 0, that is none
        if (value != null && !(value instanceof String text && (text.isEmpty() || text.equals(NO_TIME)))) {
            object.put(key, value);
        }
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

    /** The value as text (dates and times ISO), or {@code null}. */
    private static String text(final Object value) {
        return value != null ? value.toString() : null;
    }

    private static String trim(final String value) {
        return value != null ? value.trim() : null;
    }

    /** The trimmed value, or {@code null} if it is {@code null} or blank. */
    private static String nonEmpty(final String value) {
        final String text = trim(value);
        return text != null && !text.isEmpty() ? text : null;
    }
}
