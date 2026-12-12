package com.softwareag.adabas.auditing.logstash;

import static com.softwareag.adabas.auditing.logstash.TestSupport.READS;
import static com.softwareag.adabas.auditing.logstash.TestSupport.READ_UPDATE;
import static com.softwareag.adabas.auditing.logstash.TestSupport.commands;
import static com.softwareag.adabas.auditing.logstash.TestSupport.section;
import static com.softwareag.adabas.auditing.logstash.TestSupport.stck;
import static com.softwareag.adabas.auditing.logstash.TestSupport.streamMessage;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.softwareag.adabas.bufferparser.core.enums.FloatingPointFormat;
import com.softwareag.adabas.collector.sdk.DataObject;
import com.softwareag.adabas.replicatorparser.metadata.GfftFieldFormat;
import com.softwareag.adabas.replicatorparser.metadata.GfftFieldMetadata;
import com.softwareag.adabas.replicatorparser.metadata.GfftFieldType;
import com.softwareag.adabas.replicatorparser.metadata.GfftMetadata;
import com.softwareag.adabas.replicatorparser.metadata.InMemoryMetadataRepository;
import com.softwareag.adabas.replicatorparser.parser.MUFieldValue;
import com.softwareag.adabas.replicatorparser.parser.PEFieldValue;
import com.softwareag.adabas.replicatorparser.parser.ParsedField;
import com.softwareag.adabas.replicatorparser.parser.ParsedFieldValues;
import com.softwareag.adabas.replicatorparser.parser.PayloadContext;
import com.softwareag.adabas.replicatorparser.parser.TransactionDataEncoding;
import com.softwareag.adabas.replicatorparser.pojo.URBT;

/**
 * Tests of {@link AuditMapper} for the parts of the URB format that the captured AUD messages do not
 * contain (status elements, records without GFFT or of other sources), with messages built from the
 * samples or changed in place.
 */
public class AuditMapperTest {

    private static final Charset EBCDIC = Charset.forName("IBM1047");
    private static final byte EBCDIC_D = (byte) 0xC4;
    private static final byte EBCDIC_N = (byte) 0xD5;
    private static final byte EBCDIC_B = (byte) 0xC2;

    // offsets in an URBD element and in the payload of an AUD record (see the GFFT of the samples)
    private static final int URBR_FILE_NUMBER = 14;
    private static final int URBD_DATA_TYPE = 20;
    private static final int URBD_PAYLOAD = 32;
    private static final int PAYLOAD_SUB_TYPE = 2; // ab after aa (A2)
    private static final int PAYLOAD_BI_STATUS = 15; // ag after aa, ab, ac, ad (B8), ae (A2), af (A1)

    private static final TransactionDataEncoding ENCODING = new TransactionDataEncoding(ByteOrder.BIG_ENDIAN, EBCDIC,
            StandardCharsets.UTF_16BE, FloatingPointFormat.IBM_HFP);

    // ---------------------------------------------------------------------------------------------
    // status elements
    // ---------------------------------------------------------------------------------------------

    @Test
    public void statusElementIsMapped() throws IOException {
        LocalDateTime created = LocalDateTime.of(2026, 12, 1, 16, 25, 30);
        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(newMapper(), statusMessage(created));

        Assertions.assertEquals(1, events.size());
        Map<String, Object> audit = section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertEquals("AUDIT", section(audit, AuditMapper.SOURCE).get("sender"));
        Assertions.assertFalse(section(audit, AuditMapper.SOURCE).containsKey("messageTime"),
                "a store clock of 0 is no time");
        Assertions.assertFalse(audit.containsKey(AuditMapper.GENERAL));

        Map<String, Object> status = section(audit, AuditMapper.STATUS);
        Assertions.assertEquals("STAT", status.get("requestType"));
        Assertions.assertEquals(48L, status.get("responseCode"));
        Assertions.assertEquals(7L, status.get("subCode"));
        Assertions.assertEquals("ERRINFO", status.get("errorInformation"));
        Assertions.assertEquals("ABCD", status.get("statusInformation"));
        Assertions.assertEquals("EMPSQL", status.get("subscription"));
        Assertions.assertEquals(8171, status.get("databaseId"));
        Assertions.assertEquals(1, status.get("fileNumber"));
        Assertions.assertEquals(created.toString(), status.get("created"));
    }

    @Test
    public void statusElementWithoutValuesHasNoEmptyEntries() throws IOException {
        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(newMapper(), statusMessage(null));

        Map<String, Object> status = section(section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD), AuditMapper.STATUS);
        Assertions.assertFalse(status.containsKey("created"));
        Assertions.assertFalse(status.containsKey("errorInformation"));
    }

    // ---------------------------------------------------------------------------------------------
    // records that cannot be parsed or are no AUD records
    // ---------------------------------------------------------------------------------------------

    @Test
    public void recordWithoutGfftIsPassedAsNotParsed() throws IOException {
        // the GFFT is in message 0 of the stream only
        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(newMapper(), streamMessage(1));

        Assertions.assertEquals(1, events.size());
        Map<String, Object> audit = section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertTrue(audit.get(AuditMapper.NOT_PARSED).toString().contains("GFFT"));
        Map<String, Object> source = section(audit, AuditMapper.SOURCE);
        Assertions.assertEquals(8171, source.get("databaseId"));
        Assertions.assertEquals(1, source.get("fileNumber"));
        Assertions.assertEquals("EMPSQL", source.get("subscription"));
        Assertions.assertFalse(source.containsKey("fileName"), "no GFFT, no file name");
    }

    @Test
    public void recordOfOtherSourceHasAllFieldsUnderData() throws IOException {
        GfftMetadata gfft = gfftOfReads();
        for (GfftFieldMetadata field : gfft.getFields()) {
            String shortName = field.getFieldShortName();
            if (Character.isLowerCase(shortName.charAt(0))) { // no fields of the auditing server
                field.setFieldShortName("Z" + shortName.substring(1));
            }
        }
        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(newMapper(gfft), streamMessage(1));

        Assertions.assertEquals(1, events.size());
        Map<String, Object> record = section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertFalse(record.containsKey(AuditMapper.GENERAL));
        Assertions.assertFalse(record.containsKey(AuditMapper.BEFORE));
        Map<String, Object> source = section(record, AuditMapper.SOURCE);
        Assertions.assertEquals("INSERT", source.get("updateType"));
        Assertions.assertTrue(source.containsKey("isn"));
        Assertions.assertEquals("EMPL", source.get("fileName"));
        Assertions.assertEquals("EMPSQL", source.get("globalFormatId"));
        Assertions.assertNotNull(section(record, AuditMapper.DATA).get("CMDCODE"));
    }

    @Test
    public void beforeImageOfOtherSourceIsUnderBefore() throws IOException {
        GfftMetadata gfft = gfftOfReads();
        for (GfftFieldMetadata field : gfft.getFields()) {
            field.setFieldShortName(field.getFieldShortName().toUpperCase());
        }
        byte[] message = streamMessage(1);
        message[urbds(message).getFirst() + URBD_DATA_TYPE] = EBCDIC_B;

        Map<String, Object> record = section(
                AdabasAuditingInput.toEvents(newMapper(gfft), message).getFirst(), AdabasAuditingInput.EVENT_FIELD);

        Assertions.assertTrue(record.containsKey(AuditMapper.BEFORE));
        Assertions.assertFalse(record.containsKey(AuditMapper.DATA));
    }

    @Test
    public void auditFieldsGoToTheSectionOfTheirFirstLetter() throws IOException {
        GfftMetadata gfft = gfftOfReads();
        for (GfftFieldMetadata field : gfft.getFields()) {
            switch (field.getFieldShortName()) {
                case "ba" -> field.setFieldShortName("dz"); // CMDCODE: client LUW
                case "bc" -> field.setFieldShortName("fz"); // CMDID: no section of AUD
                case "AA" -> field.setFieldLongName(" "); // PERSONNEL-ID: without long name
                default -> {
                }
            }
        }
        List<Map<String, Object>> commands = commands(newMapper(gfft), streamMessage(1));

        Assertions.assertEquals(1, commands.size());
        Map<String, Object> command = commands.getFirst();
        Assertions.assertNotNull(section(command, AuditMapper.CLIENT_LUW).get("CMDCODE"));
        Assertions.assertNotNull(section(command, AuditMapper.OTHER).get("CMDID"));
        Assertions.assertFalse(section(command, AuditMapper.REQUEST).containsKey("CMDCODE"));
        Assertions.assertTrue(section(command, AuditMapper.DATA).containsKey("AA"), "short name without long name");
        Assertions.assertEquals("AA", section(command, AuditMapper.FILE_FIELDS).get("AA"), "short name as its name");
        Assertions.assertEquals("NAME", section(command, AuditMapper.FILE_FIELDS).get("AE"));
    }

    // ---------------------------------------------------------------------------------------------
    // records of one audited command
    // ---------------------------------------------------------------------------------------------

    @Test
    public void baseRecordWithDirectBeforeImageHasBefore() throws IOException {
        byte[] message = Files.readAllBytes(READS);
        int payload = urbds(message).getFirst() + URBD_PAYLOAD;
        Assertions.assertEquals(EBCDIC_D, message[payload + PAYLOAD_BI_STATUS - 1], "DA-STATUS of the sample");
        message[payload + PAYLOAD_BI_STATUS] = EBCDIC_D;

        Map<String, Object> command = commands(newMapper(), message).getFirst();

        Assertions.assertEquals(section(command, AuditMapper.DATA), section(command, AuditMapper.BEFORE));
    }

    @Test
    public void dataAndBeforeOfBaseRecordAreSeparateObjects() throws IOException {
        byte[] message = Files.readAllBytes(READS);
        message[urbds(message).getFirst() + URBD_PAYLOAD + PAYLOAD_BI_STATUS] = EBCDIC_D;

        DataObject command = newMapper().map(message).getFirst();
        DataObject data = (DataObject) command.getList().get(AuditMapper.DATA);
        DataObject before = (DataObject) command.getList().get(AuditMapper.BEFORE);

        Assertions.assertNotSame(data, before);
        Assertions.assertEquals(AuditMapper.DATA, data.getName());
        Assertions.assertEquals(AuditMapper.BEFORE, before.getName());
        data.put("ADDED", "only in data"); // as a record of SUB-TYPE 1 that follows would
        Assertions.assertFalse(before.getList().containsKey("ADDED"));
    }

    @Test
    public void recordWithoutBaseRecordStartsACommand() throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        List<Integer> urbds = urbds(message);
        Assertions.assertEquals(0, message[urbds.getFirst() + URBD_PAYLOAD + PAYLOAD_SUB_TYPE]);
        message[urbds.getFirst() + URBD_PAYLOAD + PAYLOAD_SUB_TYPE] = AuditMapper.SUB_TYPE_DATA;

        List<Map<String, Object>> commands = commands(newMapper(), message);

        Assertions.assertEquals(2, commands.size());
        Assertions.assertFalse(commands.get(0).containsKey(AuditMapper.GENERAL));
        Assertions.assertTrue(commands.get(0).containsKey(AuditMapper.DATA));
        Assertions.assertEquals("A1", section(commands.get(1), AuditMapper.REQUEST).get("CMDCODE"));
    }

    @Test
    public void recordAfterARecordThatIsNotParsedStartsACommand() throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        // L6: base record, data record, buffers record; the data record gets a file without GFFT
        int dataRecord = urbds(message).get(1) - 64; // its URBR is in front of it
        Assertions.assertEquals("URBR", new String(message, dataRecord, 4, EBCDIC));
        message[dataRecord + URBR_FILE_NUMBER + 1] = 99;

        List<Map<String, Object>> objects = new ArrayList<>();
        for (Map<String, Object> event : AdabasAuditingInput.toEvents(newMapper(), message)) {
            objects.add(section(event, AdabasAuditingInput.EVENT_FIELD));
        }

        // L6, not parsed, buffers of L6 alone, A1
        Assertions.assertEquals(4, objects.size());
        Assertions.assertEquals("L6", section(objects.get(0), AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertFalse(section(objects.get(0), AuditMapper.BUFFERS).containsKey("FORMATBUFFER"),
                "a record after one that is not parsed is not added to the command before");
        Assertions.assertTrue(objects.get(1).containsKey(AuditMapper.NOT_PARSED));
        Assertions.assertFalse(objects.get(2).containsKey(AuditMapper.GENERAL));
        Assertions.assertTrue(section(objects.get(2), AuditMapper.BUFFERS).containsKey("FORMATBUFFER"));
        Assertions.assertEquals("A1", section(objects.get(3), AuditMapper.REQUEST).get("CMDCODE"));
    }

    @Test
    public void recordWithoutSubTypeStartsACommand() throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        GfftMetadata gfft = gfftOf(message);
        for (GfftFieldMetadata field : gfft.getFields()) {
            if (field.getFieldShortName().equals("ab")) {
                field.setFieldLongName("NO-SUB-TYPE");
            }
        }
        // without the GFFT in front, which would replace the changed one
        byte[] records = Arrays.copyOfRange(message, urbh(message), message.length);

        List<Map<String, Object>> commands = commands(newMapper(gfft), records);

        // L6: base, data, buffers; A1: base, data, before, buffers
        Assertions.assertEquals(7, commands.size());
        // every record is mapped like a base record, with all its sections
        Assertions.assertEquals("L6", section(commands.get(0), AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertFalse(section(commands.get(0), AuditMapper.BUFFERS).containsKey("FORMATBUFFER"));
        Assertions.assertEquals("AA,8,A,AE,20,A,AJ,20,A.",
                section(commands.get(2), AuditMapper.BUFFERS).get("FORMATBUFFER"));
        Assertions.assertEquals("A1", section(commands.get(3), AuditMapper.REQUEST).get("CMDCODE"));
    }

    @Test
    public void recordAfterARecordOfOtherSourceStartsACommand() throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        GfftMetadata gfft = gfftOf(message);
        // the fields of the auditing server in the data record of L6 are no AUD fields any more
        byte[] records = Arrays.copyOfRange(message, urbh(message), message.length);
        GfftMetadata other = gfftOf(message);
        other.setFileNumber(99);
        for (GfftFieldMetadata field : other.getFields()) {
            field.setFieldShortName(field.getFieldShortName().toUpperCase());
        }
        int dataRecord = urbds(records).get(1) - 64;
        records[dataRecord + URBR_FILE_NUMBER + 1] = 99;

        List<Map<String, Object>> objects = new ArrayList<>();
        for (Map<String, Object> event : AdabasAuditingInput.toEvents(newMapper(gfft, other), records)) {
            objects.add(section(event, AdabasAuditingInput.EVENT_FIELD));
        }

        Assertions.assertEquals(4, objects.size());
        Assertions.assertFalse(section(objects.get(0), AuditMapper.BUFFERS).containsKey("FORMATBUFFER"));
        Assertions.assertFalse(objects.get(1).containsKey(AuditMapper.GENERAL), "record of other source");
        Assertions.assertTrue(section(objects.get(2), AuditMapper.BUFFERS).containsKey("FORMATBUFFER"));
    }

    @Test
    public void recordOfUnknownSubTypeAddsNoBuffers() throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        List<Integer> urbds = urbds(message);
        // the third record of the first command holds its buffers (SUB-TYPE 3)
        int subType = urbds.get(2) + URBD_PAYLOAD + PAYLOAD_SUB_TYPE;
        Assertions.assertEquals(AuditMapper.SUB_TYPE_BUFFERS, message[subType]);
        message[subType] = 9;

        List<Map<String, Object>> commands = commands(newMapper(), message);

        Assertions.assertEquals(2, commands.size());
        Object buffers = commands.get(0).get(AuditMapper.BUFFERS);
        Assertions.assertTrue(buffers == null || !((Map<?, ?>) buffers).containsKey("FORMATBUFFER"));
        Assertions.assertEquals("AA,8,A,AE,20,A,AJ,20,A.",
                section(commands.get(1), AuditMapper.BUFFERS).get("FORMATBUFFER"));
    }

    /**
     * Messages that fail in different places of the URB format. Since parser 3.1.0 nothing of them is
     * left in the parser; before, the part read was added to the next message.
     */
    static Stream<Arguments> messagesThatCannotBeParsed() throws IOException {
        byte[] reads = Files.readAllBytes(READS);
        byte[] readUpdate = Files.readAllBytes(READ_UPDATE);
        // READ_UPDATE: URBF 0, URBH 5232, URBT 5296, URBR 5424, URBD 5488, ..., second URBH 8320, last URBD 11456
        return Stream.of(
                Arguments.of("too short", new byte[] { (byte) 0xE4, (byte) 0xD9, (byte) 0xC2, (byte) 0xC8, 0, 0, 0, 0x40 }),
                Arguments.of("cut off in the last record", Arrays.copyOf(reads, reads.length - 100)),
                Arguments.of("cut off in the GFFT", Arrays.copyOf(readUpdate, 3000)),
                Arguments.of("cut off in the URBH", Arrays.copyOf(readUpdate, 5250)),
                Arguments.of("cut off in the URBT", Arrays.copyOf(readUpdate, 5350)),
                Arguments.of("cut off in the URBR", Arrays.copyOf(readUpdate, 5440)),
                Arguments.of("cut off in the URBD of a base record", Arrays.copyOf(readUpdate, 6000)),
                Arguments.of("cut off in the second transaction", Arrays.copyOf(readUpdate, 9000)),
                Arguments.of("unknown element", unknownElement(readUpdate)));
    }

    /** The message with the eye catcher of its URBT changed. */
    private static byte[] unknownElement(byte[] message) {
        byte[] changed = message.clone();
        System.arraycopy(ebcdic("URBX"), 0, changed, 5296, 4);
        return changed;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("messagesThatCannotBeParsed")
    public void mapperParsesTheNextMessageAsANewMapper(String description, byte[] invalid) throws IOException {
        for (byte[] next : List.of(Files.readAllBytes(READS), Files.readAllBytes(READ_UPDATE))) {
            AuditMapper mapper = newMapper();

            Assertions.assertThrows(RuntimeException.class, () -> mapper.map(invalid));

            Assertions.assertEquals(AdabasAuditingInput.toEvents(newMapper(), next),
                    AdabasAuditingInput.toEvents(mapper, next));
        }
    }

    @Test
    public void mapperKeepsTheGfftsAfterAnError() throws IOException {
        AuditMapper mapper = newMapper();
        mapper.map(CaptureFile.read(TestSupport.STREAM).getFirst()); // the GFFT of file 1

        Assertions.assertThrows(RuntimeException.class, () -> mapper.map(Arrays.copyOf(streamMessage(1), 100)));

        // the message has no GFFT of its own
        List<Map<String, Object>> commands = commands(mapper, streamMessage(1));
        Assertions.assertEquals(1, commands.size());
        Assertions.assertTrue(commands.getFirst().containsKey(AuditMapper.GENERAL));
    }

    // ---------------------------------------------------------------------------------------------
    // payloads without data image (AuditPayloadParser)
    // ---------------------------------------------------------------------------------------------

    static Stream<Arguments> payloadsThatAreParsed() {
        return Stream.of(
                Arguments.of("follows the GFFT", new int[] { EBCDIC_N, 0, 0, 0, 0x1C }, 2, null),
                // DA-STATUS N: without data image, parsed with the fields of the auditing server only
                Arguments.of("without data image", new int[] { EBCDIC_N }, 1, null),
                Arguments.of("without data and before image", new int[] { EBCDIC_N, EBCDIC_N }, 2,
                        auditStatusesAndFileGfft()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("payloadsThatAreParsed")
    public void payloadIsParsed(String description, int[] payload, int fields, GfftMetadata gfft) {
        ParsedFieldValues values = parse(gfft != null ? gfft : auditAndFileGfft(), payload);

        Assertions.assertEquals(fields, values.getFields().size());
        Assertions.assertEquals("N", values.getFields().getFirst().getValue().toString().trim());
    }

    static Stream<Arguments> payloadsThatAreRejected() {
        return Stream.of(
                // DA-STATUS D: the data of the file would be lost
                Arguments.of("with data image", auditAndFileGfft(), new int[] { EBCDIC_D }, 0),
                // BI-STATUS D: the before image of the file would be lost
                Arguments.of("with before image", auditStatusesAndFileGfft(), new int[] { EBCDIC_N, EBCDIC_D }, 0),
                Arguments.of("with data and before image", auditStatusesAndFileGfft(), new int[] { EBCDIC_D, EBCDIC_D },
                        0),
                // the retry fails as well and is kept as suppressed
                Arguments.of("empty", auditAndFileGfft(), new int[0], 1),
                Arguments.of("file fields only, not retried",
                        gfft(field(1, "AA", GfftFieldFormat.PACKED, 4, "NUMBER")), new int[] { 1 }, 0),
                Arguments.of("audit fields only, not retried",
                        gfft(field(1, "aa", GfftFieldFormat.ALPHANUMERIC, 2, "RECORD-TYPE")), new int[] { EBCDIC_N },
                        0));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("payloadsThatAreRejected")
    public void payloadIsRejected(String description, GfftMetadata gfft, int[] payload, int suppressed) {
        IllegalStateException e = Assertions.assertThrows(IllegalStateException.class, () -> parse(gfft, payload));

        Assertions.assertEquals(suppressed, e.getSuppressed().length);
    }

    static Stream<Arguments> statuses() {
        return Stream.of(
                Arguments.of("D", true),
                Arguments.of("D ", true),
                Arguments.of(" D", true),
                Arguments.of("N", false),
                Arguments.of("I", false),
                Arguments.of("", false),
                Arguments.of(null, false));
    }

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @MethodSource("statuses")
    public void imageIsDirectForStatusD(String status, boolean direct) {
        Assertions.assertEquals(direct, AuditMapper.isDirect(status));
    }

    // ---------------------------------------------------------------------------------------------
    // values
    // ---------------------------------------------------------------------------------------------

    static Stream<Arguments> values() {
        BigInteger huge = BigInteger.ONE.shiftLeft(70);
        return Stream.of(
                Arguments.of(null, null),
                Arguments.of("text", "text"),
                Arguments.of(5L, 5L),
                Arguments.of(Boolean.TRUE, Boolean.TRUE),
                Arguments.of(new BigDecimal("1.5"), new BigDecimal("1.5")),
                Arguments.of(new byte[] { 0, (byte) 0xFF, 0x10 }, "00ff10"),
                Arguments.of(BigInteger.valueOf(42), 42L),
                Arguments.of(huge, huge.toString()),
                Arguments.of(7, 7L),
                Arguments.of((short) 7, 7L),
                Arguments.of((byte) 7, 7L),
                Arguments.of(1.5f, 1.5d),
                Arguments.of(2.5d, 2.5d),
                Arguments.of(LocalDate.of(2026, 12, 3), "2026-12-03"));
    }

    @ParameterizedTest(name = "{index}: {0} -> {1}")
    @MethodSource("values")
    public void valueIsConvertedToTypeOfALogstashEvent(Object value, Object expected) {
        ParsedField field = new ParsedField(field(1, "AA", GfftFieldFormat.BINARY, 4, "X"), ParsedField.Shape.SINGLE,
                null);

        Assertions.assertEquals(expected, AuditMapper.value(field, value));
    }

    static Stream<Arguments> occurrences() {
        return Stream.of(
                Arguments.of("mixed", Set.of(), List.of(new MUFieldValue(1, "a"), new PEFieldValue(1, 3),
                        List.of(new MUFieldValue(1, 4)), "plain"), Arrays.asList("a", 3L, List.of(4L), "plain")),
                Arguments.of("empty", Set.of(), List.of(), List.of()),
                // an occurrence of a periodic group that is SQL null has no value
                Arguments.of("SQL null occurrence", Set.of(2),
                        List.of(new PEFieldValue(1, "x"), new PEFieldValue(2, "y"), new PEFieldValue(3, "z")),
                        Arrays.asList("x", null, "z")),
                Arguments.of("all SQL null", Set.of(1, 2), List.of(new PEFieldValue(1, 1), new PEFieldValue(2, 2)),
                        Arrays.asList(null, null)),
                // multiple values are not periodic: no SQL null of a range
                Arguments.of("multiple values of an SQL null range", Set.of(1),
                        List.of(new MUFieldValue(1, "a"), new MUFieldValue(2, "b")), List.of("a", "b")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("occurrences")
    public void occurrencesAreLists(String description, Set<Integer> sqlNullRanges, List<Object> occurrences,
            List<Object> expected) throws ReflectiveOperationException {
        ParsedField field = periodicField(sqlNullRanges);

        Assertions.assertEquals(expected, AuditMapper.value(field, occurrences));
    }

    /** A field of a periodic group whose occurrences in the ranges are SQL null, as the parser reports it. */
    private static ParsedField periodicField(Set<Integer> sqlNullRanges) throws ReflectiveOperationException {
        Constructor<ParsedField> constructor = ParsedField.class.getDeclaredConstructor(GfftFieldMetadata.class,
                ParsedField.Shape.class, Object.class, boolean.class, GfftFieldMetadata.class, boolean.class, Set.class);
        constructor.setAccessible(true);
        return constructor.newInstance(field(1, "AA", GfftFieldFormat.ALPHANUMERIC, 4, "X"),
                ParsedField.Shape.PERIODIC_GROUP, null, false, null, false, sqlNullRanges);
    }

    // ---------------------------------------------------------------------------------------------
    // TIMESTAMP and sender in the records of a message
    // ---------------------------------------------------------------------------------------------

    /** Offset of TIMESTAMP (ad, B8) in the payload of an AUD record, after aa, ab and ac. */
    private static final int PAYLOAD_TIMESTAMP = 4;

    static Stream<Arguments> timestamps() {
        return Stream.of(
                Arguments.of(stck(LocalDateTime.parse("2026-12-04T08:15:00.000001")), "2026-12-04T08:15:00.000001"),
                Arguments.of(1L << 12, "1900-01-01T00:00:00.000001"),
                // a store clock of 0 is no time: the value as it is
                Arguments.of(0L, null));
    }

    @ParameterizedTest(name = "store clock {0} -> {1}")
    @MethodSource("timestamps")
    public void timestampOfTheCommandIsAnIsoTime(long stck, String expected) throws IOException {
        byte[] message = Files.readAllBytes(READ_UPDATE);
        ByteBuffer.wrap(message).putLong(urbds(message).getFirst() + URBD_PAYLOAD + PAYLOAD_TIMESTAMP, stck);

        Object timestamp = section(commands(newMapper(), message).getFirst(), AuditMapper.GENERAL).get("TIMESTAMP");

        if (expected != null) {
            Assertions.assertEquals(expected, timestamp);
        } else {
            Assertions.assertFalse(timestamp instanceof String text && text.contains("T"), "no time: " + timestamp);
        }
    }

    @ParameterizedTest(name = "sender \"{0}\"")
    @ValueSource(strings = { "", "   ", "\u0000" })
    public void statusElementWithoutSenderHasNoSender(String blank) throws IOException {
        byte[] message = statusMessage(null);
        int sender = indexOf(message, ebcdic("AUDIT"));
        Assertions.assertTrue(sender >= 0 && sender < 64, "sender in the URBH");
        byte[] padded = Arrays.copyOf(ebcdic((blank + " ").repeat(8)), 8);
        System.arraycopy(padded, 0, message, sender, padded.length);

        List<DataObject> objects = newMapper().map(message);
        Assertions.assertEquals(1, objects.size());
        Assertions.assertEquals(AdabasAuditingInput.EVENT_FIELD, objects.getFirst().getName(),
                "the object is named after the event field instead of the sender");

        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(newMapper(), message);

        Assertions.assertEquals(1, events.size());
        Map<String, Object> audit = section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertFalse(section(audit, AuditMapper.SOURCE).containsKey("sender"));
        Assertions.assertTrue(audit.containsKey(AuditMapper.STATUS));
    }

    private static int indexOf(byte[] bytes, byte[] part) {
        for (int i = 0; i + part.length <= bytes.length; i++) {
            if (Arrays.equals(bytes, i, i + part.length, part, 0, part.length)) {
                return i;
            }
        }
        return -1;
    }

    static Stream<Arguments> storeClockValues() {
        // 2026-11-12T10:27:38.523921 as written by AUD
        String time = "2026-11-12T10:27:38.523921";
        long stck = stck(LocalDateTime.parse(time));
        return Stream.of(
                Arguments.of(stck, time),
                Arguments.of(ByteBuffer.allocate(8).putLong(stck).array(), time),
                Arguments.of(BigInteger.valueOf(stck), time),
                Arguments.of(1L << 12, "1900-01-01T00:00:00.000001"),
                Arguments.of(BigInteger.ONE.shiftLeft(70), null),
                Arguments.of(new byte[4], null), // not 8 bytes
                Arguments.of(new byte[8], null),
                Arguments.of(0L, null),
                Arguments.of("no store clock", null),
                Arguments.of(null, null));
    }

    @ParameterizedTest(name = "{index}: {0} -> {1}")
    @MethodSource("storeClockValues")
    public void storeClockValueIsIsoTime(Object value, String expected) {
        Assertions.assertEquals(expected, AuditMapper.stckToTime(value));
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private static AuditMapper newMapper(GfftMetadata... gffts) {
        InMemoryMetadataRepository repository = new InMemoryMetadataRepository();
        for (GfftMetadata gfft : gffts) {
            repository.addMetadata(gfft);
        }
        return new AuditMapper(repository);
    }

    /** The GFFT of file 1 of database 8171, as AUD sent it with the samples. */
    private static GfftMetadata gfftOfReads() throws IOException {
        return gfftOf(Files.readAllBytes(READS));
    }

    /** The GFFT that AUD sent in front of the records of the message. */
    private static GfftMetadata gfftOf(byte[] message) {
        InMemoryMetadataRepository repository = new InMemoryMetadataRepository();
        new AuditMapper(repository).map(message);
        Assertions.assertEquals(1, repository.getAllMetadata().size());
        return repository.getAllMetadata().getFirst();
    }

    /** The offset of the first URBH of the message, after the GFFT in front. */
    private static int urbh(byte[] message) {
        int offset = 0;
        while (!new String(message, offset, 4, EBCDIC).equals("URBH")) {
            offset += ByteBuffer.wrap(message).getInt(offset + 4);
        }
        return offset;
    }

    /** URBH of a sample followed by a URBS element. */
    private static byte[] statusMessage(LocalDateTime created) throws IOException {
        byte[] urbh = Arrays.copyOf(streamMessage(1), 64);
        ByteBuffer urbs = ByteBuffer.allocate(128);
        urbs.put(0, ebcdic("URBS")).putInt(4, 128);
        urbs.put(16, ebcdic("STAT")).put(20, ebcdic("ABCD"));
        if (created != null) {
            urbs.putLong(24, stck(created));
            urbs.putInt(32, 48).putInt(36, 7).put(40, ebcdic("ERRINFO "));
        }
        urbs.put(56, ebcdic("EMPSQL  "));
        urbs.putInt(88, 1).putShort(92, (short) 8171).putShort(94, (short) 1).putInt(96, 128);
        return ByteBuffer.allocate(64 + 128).put(urbh).putInt(12, 64 + 128).put(64, urbs.array()).array();
    }

    private static byte[] ebcdic(String text) {
        return text.getBytes(EBCDIC);
    }

    /** The offsets of the URBD elements of the message. */
    private static List<Integer> urbds(byte[] message) {
        List<Integer> offsets = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(message);
        int offset = 0;
        while (offset + 8 <= message.length) {
            String eyeCatcher = new String(message, offset, 4, EBCDIC);
            int length = buffer.getInt(offset + 4);
            if (eyeCatcher.equals("URBD")) {
                offsets.add(offset);
            }
            Assertions.assertTrue(length > 0, "element " + eyeCatcher + " of length " + length);
            offset += length;
        }
        return offsets;
    }

    private static GfftMetadata auditAndFileGfft() {
        return gfft(field(1, "aa", GfftFieldFormat.ALPHANUMERIC, 1, "DA-STATUS"),
                field(2, "AA", GfftFieldFormat.PACKED, 4, "NUMBER"));
    }

    private static GfftMetadata auditStatusesAndFileGfft() {
        return gfft(field(1, "aa", GfftFieldFormat.ALPHANUMERIC, 1, "DA-STATUS"),
                field(2, "ab", GfftFieldFormat.ALPHANUMERIC, 1, "BI-STATUS"),
                field(3, "AA", GfftFieldFormat.PACKED, 4, "NUMBER"));
    }

    private static GfftMetadata gfft(GfftFieldMetadata... fields) {
        return GfftMetadata.builder().dbId(1).fileNumber(2).globalFormatId("TEST").fileName("TESTFILE")
                .subscription(Optional.empty()).flags(Set.of()).fields(List.of(fields)).build();
    }

    // ---------------------------------------------------------------------------------------------
    // transactions continued in a later message
    // ---------------------------------------------------------------------------------------------

    @Test
    public void continuedTransactionNeedsTheMessageOfItsBegin() throws IOException {
        AuditMapper mapper = new AuditMapper(new InMemoryMetadataRepository());

        Assertions.assertFalse(commands(mapper, TestSupport.transactionBegin()).isEmpty());
        Assertions.assertEquals(AuditMapper.Continuity.BEGINS, mapper.lastContinuity());
        List<Map<String, Object>> continued = commands(mapper, TestSupport.transactionContinued());
        Assertions.assertEquals(AuditMapper.Continuity.CONTINUES, mapper.lastContinuity());
        Assertions.assertEquals("A1", section(continued.getFirst(), AuditMapper.REQUEST).get("CMDCODE"));
    }

    @Test
    public void continuedTransactionWithoutItsBeginCannotBeParsed() throws IOException {
        AuditMapper mapper = new AuditMapper(new InMemoryMetadataRepository());
        commands(mapper, TestSupport.transactionBegin()); // GFFT only would do, but the URBT is needed
        AuditMapper fresh = new AuditMapper(new InMemoryMetadataRepository());

        Assertions.assertThrows(RuntimeException.class, () -> fresh.map(TestSupport.transactionContinued()));
        Assertions.assertEquals(AuditMapper.Continuity.NONE, fresh.lastContinuity());
    }

    // ---------------------------------------------------------------------------------------------
    // commands continued in the next message
    // ---------------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0} record(s) of A1 in the first message")
    @ValueSource(ints = { 1, 2, 3 })
    public void commandContinuedInTheNextMessageIsCompleted(int records) throws IOException {
        List<Map<String, Object>> whole = commands(newMapper(), Files.readAllBytes(READ_UPDATE));
        byte[][] messages = TestSupport.commandSplit(records);
        AuditMapper mapper = newMapper();

        List<Map<String, Object>> first = commands(mapper, messages[0]);
        Assertions.assertTrue(mapper.hasPending(), "A1 lacks records");
        List<Map<String, Object>> second = commands(mapper, messages[1]);

        Assertions.assertFalse(mapper.hasPending());
        Assertions.assertEquals(List.of(whole.get(0)), first, "L6 only, A1 is kept back");
        Assertions.assertEquals(List.of(whole.get(1)), second, "A1 with all its records");
        Assertions.assertEquals(AuditMapper.Continuity.CONTINUES, mapper.lastContinuity());
    }

    @ParameterizedTest(name = "{0} record(s) of A1 in the first message")
    @ValueSource(ints = { 1, 2, 3 })
    public void commandKeptBackHasTheRecordsOfItsMessage(int records) throws IOException {
        AuditMapper mapper = newMapper();
        commands(mapper, TestSupport.commandSplit(records)[0]);

        List<DataObject> flushed = mapper.flush();

        Assertions.assertEquals(1, flushed.size());
        Map<String, Object> command = AdabasAuditingInput.convertToHashMap(flushed.getFirst());
        Assertions.assertEquals("A1", section(command, AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertEquals("I", section(command, AuditMapper.GENERAL).get(AuditMapper.FB_STATUS));
        Assertions.assertEquals(records >= 2, command.containsKey(AuditMapper.DATA), "data record");
        Assertions.assertEquals(records >= 3, command.containsKey(AuditMapper.BEFORE), "before image record");
        Assertions.assertFalse(command.containsKey(AuditMapper.BUFFERS), "the buffers record is the last");
        Assertions.assertFalse(mapper.hasPending());
        Assertions.assertTrue(mapper.flush().isEmpty(), "passed on once");
    }

    @Test
    public void mapperWithoutCommandKeptBackFlushesNothing() {
        Assertions.assertTrue(newMapper().flush().isEmpty());
    }

    static Stream<Arguments> completeMessages() {
        return Stream.of(
                Arguments.of("data, before image and buffers in records of their own", READ_UPDATE),
                Arguments.of("data and buffers in the base record", READS),
                Arguments.of("commands without data image", TestSupport.NO_DATA_IMAGE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("completeMessages")
    public void commandWithAllItsRecordsIsNotKeptBack(String description, java.nio.file.Path sample)
            throws IOException {
        AuditMapper mapper = newMapper();
        List<DataObject> objects = mapper.map(Files.readAllBytes(sample));

        Assertions.assertFalse(objects.isEmpty());
        Assertions.assertFalse(mapper.hasPending());
    }

    static Stream<Arguments> messagesThatDoNotContinueTheCommand() throws IOException {
        return Stream.of(
                Arguments.of("transactions that begin", Files.readAllBytes(READS), 5, "L1"),
                Arguments.of("status element", statusMessage(null), 1, null),
                // the records of L6 as a continuation of the transaction of A1: they start with a base record
                Arguments.of("continuation starting with a base record",
                        TestSupport.continuation(5424, 8320), 1, "L6"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("messagesThatDoNotContinueTheCommand")
    public void commandKeptBackIsPassedOnAsItIsBeforeAMessageThatDoesNotComplete(String description, byte[] next,
            int objectsOfNext, String commandOfNext) throws IOException {
        AuditMapper mapper = newMapper();
        commands(mapper, TestSupport.commandSplit(1)[0]);

        List<Map<String, Object>> objects = new ArrayList<>();
        for (Map<String, Object> event : AdabasAuditingInput.toEvents(mapper, next)) {
            objects.add(section(event, AdabasAuditingInput.EVENT_FIELD));
        }

        Assertions.assertEquals(1 + objectsOfNext, objects.size());
        Map<String, Object> keptBack = objects.getFirst();
        Assertions.assertEquals("A1", section(keptBack, AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertFalse(keptBack.containsKey(AuditMapper.DATA), "the data record did not come");
        Map<String, Object> following = objects.get(1);
        if (commandOfNext != null) {
            Assertions.assertEquals(commandOfNext, section(following, AuditMapper.REQUEST).get("CMDCODE"));
        } else {
            Assertions.assertTrue(following.containsKey(AuditMapper.STATUS));
        }
        Assertions.assertFalse(mapper.hasPending());
    }

    @Test
    public void commandKeptBackStaysAfterAMessageThatCannotBeParsed() throws IOException {
        byte[][] messages = TestSupport.commandSplit(1);
        AuditMapper mapper = newMapper();
        commands(mapper, messages[0]);

        Assertions.assertThrows(RuntimeException.class, () -> mapper.map(Arrays.copyOf(messages[1], 100)));
        Assertions.assertTrue(mapper.hasPending());

        List<Map<String, Object>> completed = commands(mapper, messages[1]);
        Assertions.assertEquals(1, completed.size());
        Assertions.assertTrue(completed.getFirst().containsKey(AuditMapper.BEFORE));
    }

    @Test
    public void commandKeptBackStaysAfterAMessageWithAGfftOnly() throws IOException {
        byte[][] messages = TestSupport.commandSplit(1);
        AuditMapper mapper = newMapper();
        commands(mapper, messages[0]);
        byte[] gfftOnly = Arrays.copyOf(Files.readAllBytes(READ_UPDATE), 5232); // the URBF in front

        Assertions.assertTrue(mapper.map(gfftOnly).isEmpty());
        Assertions.assertEquals(AuditMapper.Continuity.NONE, mapper.lastContinuity());
        Assertions.assertTrue(mapper.hasPending());
        Assertions.assertEquals(1, commands(mapper, messages[1]).size());
    }

    static Stream<Arguments> indirectStatuses() {
        return Stream.of(
                Arguments.of("I", true),
                Arguments.of("I ", true),
                Arguments.of(" I", true),
                Arguments.of("D", false),
                Arguments.of("N", false),
                Arguments.of("", false),
                Arguments.of(null, false));
    }

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @MethodSource("indirectStatuses")
    public void partFollowsForStatusI(String status, boolean indirect) {
        Assertions.assertEquals(indirect, AuditMapper.isIndirect(status));
    }

    static Stream<Arguments> transactionBegins() {
        URBT begin = urbt("SUB1", 8171, 7);
        return Stream.of(
                Arguments.of("same values", begin, urbt("SUB1", 8171, 7), true),
                Arguments.of("subscription padded", begin, urbt("SUB1    ", 8171, 7), true),
                Arguments.of("other transaction", begin, urbt("SUB1", 8171, 8), false),
                Arguments.of("other database", begin, urbt("SUB1", 17010, 7), false),
                Arguments.of("other subscription", begin, urbt("SUB2", 8171, 7), false),
                Arguments.of("without subscription", urbt(null, 8171, 7), urbt(null, 8171, 7), true),
                Arguments.of("one without subscription", begin, urbt(null, 8171, 7), false),
                Arguments.of("one without begin", begin, null, false),
                Arguments.of("other without begin", null, begin, false),
                Arguments.of("both without begin", null, null, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("transactionBegins")
    public void transactionIsTheSameForTheSameBegin(String description, URBT begin, URBT other, boolean same) {
        Assertions.assertEquals(same, AuditMapper.isSameTransaction(begin, other));
    }

    private static URBT urbt(String subscription, int databaseId, long sequenceNumber) {
        URBT urbt = new URBT();
        urbt.setSubscriptionName(subscription);
        urbt.setAdabasDatabaseID(databaseId);
        urbt.setTransactionSequenceNumber(sequenceNumber);
        return urbt;
    }

    private static GfftFieldMetadata field(int index, String shortName, GfftFieldFormat format, int length,
            String longName) {
        return GfftFieldMetadata.builder().elementIndex(index).fieldShortName(shortName).fieldFormat(format)
                .fieldTypes(Set.of(GfftFieldType.NORMAL)).fieldLength(length).flags(Set.of())
                .fieldLongName(longName).build();
    }

    private static ParsedFieldValues parse(GfftMetadata gfft, int... payload) {
        byte[] bytes = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) {
            bytes[i] = (byte) payload[i];
        }
        return new AuditMapper.AuditPayloadParser().parse(bytes, new PayloadContext(gfft, ENCODING));
    }

    @Test
    public void printableEscapesLineBreaksAndControlCharacters() {
        Assertions.assertEquals("a\\u000a2026-01-01 ERROR forged\\u000d\\u2028\\u0000b",
                AuditMapper.printable("a\n2026-01-01 ERROR forged\r\u2028\u0000b"));
        Assertions.assertEquals("ÄÖü EMPL 1.5", AuditMapper.printable("ÄÖü EMPL 1.5"));
        Assertions.assertNull(AuditMapper.printable(null));
    }

    @Test
    public void printableEscapesTheParagraphSeparator() {
        Assertions.assertEquals("a\\u2029b", AuditMapper.printable("a\u2029b"));
    }

    // ---------------------------------------------------------------------------------------------
    // NC fields: the null indicator (S element) of BIRTH (AH) in the READS sample
    // ---------------------------------------------------------------------------------------------

    /**
     * Offset of the null indicator AHS (N@BIRTH, 2 bytes) in the payload of the first record of {@link
     * TestSupport#READS}: after MAR-STAT and SEX ({@code MM}) and BIRTH (packed date, 4 bytes).
     */
    private static final int READS_BIRTH_INDICATOR = URBD_PAYLOAD + 376;

    /** {@link TestSupport#READS} with the null indicator of BIRTH in the first command set to the value. */
    private static byte[] readsWithBirthIndicator(int indicator) throws IOException {
        byte[] message = Files.readAllBytes(READS);
        int offset = urbds(message).getFirst() + READS_BIRTH_INDICATOR;
        Assertions.assertArrayEquals(new byte[] { (byte) 0xD4, (byte) 0xD4, 0x07, 0x12, 0x04, 0x0F, 0, 0 },
                Arrays.copyOfRange(message, offset - 6, offset + 2), "MAR-STAT, SEX, BIRTH and AHS of the sample");
        message[offset] = (byte) (indicator >> 8);
        message[offset + 1] = (byte) indicator;
        return message;
    }

    @Test
    public void ncFieldThatIsSqlNullIsNullInData() throws IOException {
        Map<String, Object> command = commands(newMapper(), readsWithBirthIndicator(0xFFFF)).getFirst();

        Map<String, Object> data = section(command, AuditMapper.DATA);
        Assertions.assertTrue(data.containsKey("BIRTH"), "an SQL null value is passed as null, not left out");
        Assertions.assertNull(data.get("BIRTH"));
        Assertions.assertEquals("M", data.get("SEX"), "the fields around it are read as before");
        Assertions.assertEquals("ZI SUD EST", ((List<?>) data.get("ADDRESS-LINE")).getFirst());
        Assertions.assertEquals("BIRTH", section(command, AuditMapper.FILE_FIELDS).get("AH"));
    }

    @ParameterizedTest(name = "indicator {0}")
    @ValueSource(ints = { 0x0000, 0x0005 }) // significant, unexpected
    public void ncFieldThatIsNotSqlNullKeepsItsValue(int indicator) throws IOException {
        Object birth = section(commands(newMapper(), Files.readAllBytes(READS)).getFirst(), AuditMapper.DATA)
                .get("BIRTH");
        Assertions.assertNotNull(birth, "BIRTH of the sample");

        Map<String, Object> command = commands(newMapper(), readsWithBirthIndicator(indicator)).getFirst();

        Assertions.assertEquals(birth, section(command, AuditMapper.DATA).get("BIRTH"));
    }

    @ParameterizedTest(name = "indicator {0}")
    @ValueSource(ints = { 0x0000, 0xFFFF })
    public void nullIndicatorIsNoFieldOfItsOwn(int indicator) throws IOException {
        Map<String, Object> command = commands(newMapper(), readsWithBirthIndicator(indicator)).getFirst();

        for (Map.Entry<String, Object> section : command.entrySet()) {
            if (section.getValue() instanceof Map<?, ?> fields) {
                Assertions.assertFalse(fields.containsKey("N@BIRTH"), "N@BIRTH in " + section.getKey());
                Assertions.assertFalse(fields.containsValue("N@BIRTH"), "N@BIRTH in " + section.getKey());
            }
        }
        Assertions.assertEquals(25, section(command, AuditMapper.FILE_FIELDS).size(), "AA to AZ, AH once");
    }
}
