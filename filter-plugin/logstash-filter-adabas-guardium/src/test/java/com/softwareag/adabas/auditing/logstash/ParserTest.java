package com.softwareag.adabas.auditing.logstash;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import com.ibm.guardium.universalconnector.commons.structures.Accessor;
import com.ibm.guardium.universalconnector.commons.structures.ExceptionRecord;
import com.ibm.guardium.universalconnector.commons.structures.Record;
import com.ibm.guardium.universalconnector.commons.structures.Sentence;
import com.ibm.guardium.universalconnector.commons.structures.SessionLocator;

/** Tests of {@link Parser} with audited commands as the input plug-in passes them. */
public class ParserTest {

    static Stream<Arguments> audits() {
        return Stream.of(
                Arguments.of(Map.of(Constants.SECTION_GENERAL, Map.of()), true),
                Arguments.of(Map.of(Constants.SECTION_GENERAL, "text"), false),
                Arguments.of(Map.of("status", Map.of()), false),
                // records of a command whose base record is missing: no general, but fileFields
                Arguments.of(Map.of(Constants.SECTION_SOURCE, Map.of(), Constants.SECTION_FILE_FIELDS, Map.of(),
                        Constants.SECTION_BUFFERS, Map.of(Constants.BUFFER_FORMAT_BUFFER, "AA.")), true),
                Arguments.of(Map.of(Constants.SECTION_SOURCE, Map.of(), Constants.SECTION_FILE_FIELDS, Map.of(),
                        "data", Map.of("AA", "1")), true),
                Arguments.of(Map.of(Constants.SECTION_REQUEST, Map.of()), true),
                // a record that is no AUD record
                Arguments.of(Map.of(Constants.SECTION_SOURCE, Map.of(), "data", Map.of("AA", "1")), false),
                Arguments.of(Map.of(Constants.SECTION_SOURCE, Map.of()), false),
                Arguments.of(Map.of(), false));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("audits")
    public void isCommandOnlyWithASectionOfACommand(Map<String, Object> audit, boolean command) {
        Assertions.assertEquals(command, Parser.isCommand(audit));
    }

    @Test
    public void mapsAllFieldsOfACommand() {
        Map<String, Object> audit = command();
        section(audit, Constants.SECTION_SOURCE).putAll(Map.of(Constants.SOURCE_DATABASE_ID, 17010L,
                Constants.SOURCE_SENDER, " AUDIT ", Constants.SOURCE_FILE_NAME, "EMPL"));
        section(audit, Constants.SECTION_GENERAL).put(Constants.GENERAL_TIMESTAMP, "2026-11-12T10:27:38.523921");
        section(audit, Constants.SECTION_REQUEST).putAll(Map.of(Constants.ACBX_CMD_CODE, "L3",
                Constants.RECORD_SESSION_ID, "01000101", Constants.ACBX_ISN, 478L));
        section(audit, Constants.SECTION_CLIENT).putAll(Map.of(Constants.ACCESSOR_DB_USER, "NATUSER",
                Constants.ACCESSOR_SECURITY_USER, "SECUSER", Constants.RECORD_APP_USER_NAME, "TPUSER",
                Constants.ACCESSOR_SERVER_HOST_NAME, "LPAR1", Constants.ACCESSOR_SOURCE_PROGRAM, "NATPROG1"));
        section(audit, Constants.SECTION_CLIENT_LUW).putAll(Map.of(Constants.LUW_USER_ID, "luwuser",
                Constants.LUW_PROGRAM_NAME, "program.exe", Constants.LUW_HOST_NAME, "host1",
                Constants.LUW_MACHINE_NAME, "machine1", Constants.LUW_OPERATING_SYSTEM_NAME, "Linux"));
        section(audit, Constants.SECTION_BUFFERS).put(Constants.BUFFER_FORMAT_BUFFER, "AA,AE.");

        Record record = Parser.parseRecord(audit);

        Assertions.assertEquals("17010", record.getDbName());
        Assertions.assertEquals("01000101", record.getSessionId());
        Assertions.assertEquals("TPUSER", record.getAppUserName());
        Assertions.assertEquals(millis("2026-11-12T10:27:38.523"), record.getTime().getTimstamp());
        Assertions.assertNull(record.getException());

        Accessor accessor = record.getAccessor();
        Assertions.assertEquals("NATUSER", accessor.getDbUser());
        Assertions.assertEquals("LPAR1", accessor.getServerHostName());
        Assertions.assertEquals("NATPROG1", accessor.getSourceProgram());
        Assertions.assertEquals("host1", accessor.getClientHostName());
        Assertions.assertEquals("Linux", accessor.getClientOs());
        Assertions.assertEquals("luwuser", accessor.getOsUser());
        Assertions.assertEquals("AUDIT", accessor.getServiceName());
        Assertions.assertEquals(Constants.DATA_PROTOCOL_STRING, accessor.getDbProtocol());
        Assertions.assertEquals(Constants.SERVER_TYPE_STRING, accessor.getServerType());
        Assertions.assertEquals(Accessor.LANGUAGE_FREE_TEXT_STRING, accessor.getLanguage());
        Assertions.assertEquals(Accessor.DATA_TYPE_GUARDIUM_SHOULD_NOT_PARSE_SQL, accessor.getDataType());
        Assertions.assertEquals("", accessor.getClient_mac());
        Assertions.assertEquals("", accessor.getServerOs());

        Sentence sentence = sentence(record);
        Assertions.assertEquals("L3", sentence.getVerb());
        Assertions.assertEquals("EMPL", sentence.getObjects().getFirst().getName());
        Assertions.assertEquals("FILE", sentence.getObjects().getFirst().getType());
        Assertions.assertEquals(List.of("PERSONNEL-ID", "NAME"), sentence.getFields());
    }

    @Test
    public void commandWithoutAnyValuesHasDefaults() {
        Map<String, Object> audit = new HashMap<>();
        audit.put(Constants.SECTION_GENERAL, new HashMap<>());
        audit.put(Constants.SECTION_SOURCE, "no section");

        long before = System.currentTimeMillis();
        Record record = Parser.parseRecord(audit);

        Assertions.assertEquals("", record.getDbName());
        Assertions.assertEquals("", record.getSessionId());
        assertCurrentTime(before, record);
        Assertions.assertEquals("", record.getAccessor().getDbUser());
        Assertions.assertEquals("", record.getAccessor().getSourceProgram());
        Assertions.assertEquals("", record.getAccessor().getServiceName());
        Sentence sentence = sentence(record);
        Assertions.assertEquals("UNKNOWN", sentence.getVerb());
        Assertions.assertTrue(sentence.getObjects().isEmpty(), "no file name");
        Assertions.assertTrue(sentence.getFields() == null || sentence.getFields().isEmpty(), "no format buffer");
        assertDefaultSessionLocator(record);
    }

    @ParameterizedTest(name = "section {0} is no map")
    @CsvSource({ Constants.SECTION_SOURCE, Constants.SECTION_REQUEST, Constants.SECTION_CLIENT,
            Constants.SECTION_CLIENT_LUW, Constants.SECTION_BUFFERS, Constants.SECTION_FILE_FIELDS })
    public void sectionThatIsNoMapIsEmpty(String section) {
        Map<String, Object> audit = command();
        Record expected = Parser.parseRecord(audit);
        audit.put(section, List.of("no section"));

        Record record = Parser.parseRecord(audit);

        Assertions.assertEquals(expected.getDbName(), record.getDbName());
        Assertions.assertEquals(expected.getAccessor().getDbUser(), record.getAccessor().getDbUser());
        Assertions.assertEquals(sentence(expected).getVerb(), sentence(record).getVerb());
    }

    @Test
    public void sessionLocatorHasTheDefaults() {
        assertDefaultSessionLocator(Parser.parseRecord(command()));
    }

    private static void assertDefaultSessionLocator(Record record) {
        SessionLocator locator = record.getSessionLocator();
        Assertions.assertNotNull(locator);
        Assertions.assertEquals("0.0.0.0", locator.getClientIp());
        Assertions.assertEquals("0.0.0.0", locator.getServerIp());
        Assertions.assertEquals(SessionLocator.PORT_DEFAULT, locator.getClientPort());
        Assertions.assertEquals(SessionLocator.PORT_DEFAULT, locator.getServerPort());
        Assertions.assertFalse(locator.isIpv6());
    }

    // ---------------------------------------------------------------------------------------------
    // database, time, user, program and host: the first field with a value
    // ---------------------------------------------------------------------------------------------

    static Stream<Arguments> databases() {
        return Stream.of(
                Arguments.of(17010L, 8171L, "17010"),
                Arguments.of(null, "  8171 ", "8171"), // DBID of the request, as text
                Arguments.of("DB1", 12.0d, "12"), // no number: DBID of the request
                Arguments.of(null, "12.0", "12"), // a whole number as text, like as number
                Arguments.of(1.5d, "1.5", ""), // no whole number, as number or as text: 0
                Arguments.of(Double.NaN, 1e30d, ""), // not a number, too large for a long
                Arguments.of(0L, 8171L, "8171"), // database ID 0: DBID of the request
                Arguments.of(" 0 ", "0", ""), // no database: empty, not "0"
                Arguments.of(0L, 0L, ""),
                Arguments.of(null, List.of(1), ""),
                Arguments.of(null, null, ""));
    }

    @ParameterizedTest(name = "databaseId {0}, DBID {1} -> {2}")
    @MethodSource("databases")
    public void databaseOfTheSourceElseOfTheRequest(Object databaseId, Object dbid, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_SOURCE, Constants.SOURCE_DATABASE_ID, databaseId);
        putIfNotNull(audit, Constants.SECTION_REQUEST, Constants.ACBX_DBID, dbid);

        Assertions.assertEquals(expected, Parser.parseRecord(audit).getDbName());
    }

    @ParameterizedTest(name = "TIMESTAMP ''{0}'', commit time ''{1}'' -> {2}")
    @CsvSource(nullValues = "-", value = {
            "2026-11-12T10:27:38.523921, 2026-11-11T14:34:21.125427, 2026-11-12T10:27:38.523",
            "-,                          2026-11-11T14:34:21.125427, 2026-11-11T14:34:21.125",
            "'',                         2026-11-11T14:34:21.125427, 2026-11-11T14:34:21.125",
            "12.11.2026 10:27,           2026-11-11T14:34:21.125427, 2026-11-11T14:34:21.125",
            "12.11.2026 10:27,           no time,                    -",
            // with a zone or offset, the time is in that zone
            "2026-11-12T10:27:38Z,       2026-11-11T14:34:21.125427, 2026-11-12T10:27:38",
            "2026-11-12T11:27:38+01:00,  2026-11-11T14:34:21.125427, 2026-11-12T10:27:38",
            "2026-11-12T11:27:38+01:00[Europe/Berlin], -,            2026-11-12T10:27:38",
            "-,                          2026-11-11T14:34:21+01:00,  2026-11-11T13:34:21",
            "12.11.2026 10:27,           2026-11-11T14:34:21Z,       2026-11-11T14:34:21",
            "-,                          -,                          -" })
    public void timeOfTheCommandElseCommitTime(String timestamp, String commitTime, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_GENERAL, Constants.GENERAL_TIMESTAMP, timestamp);
        putIfNotNull(audit, Constants.SECTION_SOURCE, Constants.SOURCE_COMMIT_TIME, commitTime);

        long before = System.currentTimeMillis();
        Record record = Parser.parseRecord(audit);

        if (expected == null) {
            assertCurrentTime(before, record); // no valid time
        } else {
            Assertions.assertEquals(millis(expected), record.getTime().getTimstamp());
        }
    }

    @ParameterizedTest(name = "TIMESTAMP ''{0}'' -> offset {1} min")
    @CsvSource({ "2026-11-12T10:27:38.523921, 0", "2026-11-12T10:27:38Z, 0", "2026-11-12T11:27:38+01:00, 60",
            "2026-11-12T05:27:38-05:00, -300" })
    public void offsetOfTheZone(String timestamp, int expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_GENERAL, Constants.GENERAL_TIMESTAMP, timestamp);

        Assertions.assertEquals(expected, Parser.parseRecord(audit).getTime().getMinOffsetFromGMT());
    }

    @ParameterizedTest(name = "NATUID ''{0}'', SECUID ''{1}'', USERID ''{2}'' -> ''{3}''")
    @CsvSource(nullValues = "-", value = {
            "NATUSER, SECUSER, luwuser, NATUSER",
            "'   ',   SECUSER, luwuser, SECUSER",
            "-,       -,       luwuser, luwuser",
            "-,       -,       -,       ''" })
    public void dbUserIsTheFirstUserWithAValue(String natuid, String secuid, String userid, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_CLIENT, Constants.ACCESSOR_DB_USER, natuid);
        putIfNotNull(audit, Constants.SECTION_CLIENT, Constants.ACCESSOR_SECURITY_USER, secuid);
        putIfNotNull(audit, Constants.SECTION_CLIENT_LUW, Constants.LUW_USER_ID, userid);

        Assertions.assertEquals(expected, Parser.parseRecord(audit).getAccessor().getDbUser());
    }

    @ParameterizedTest(name = "NATPROG ''{0}'', PROGRAM-NAME ''{1}'' -> ''{2}''")
    @CsvSource(nullValues = "-", value = {
            "NATPROG1, program.exe, NATPROG1",
            "-,        program.exe, program.exe",
            "-,        -,           ''" })
    public void sourceProgramOfNaturalElseOfTheClient(String natprog, String programName, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_CLIENT, Constants.ACCESSOR_SOURCE_PROGRAM, natprog);
        putIfNotNull(audit, Constants.SECTION_CLIENT_LUW, Constants.LUW_PROGRAM_NAME, programName);

        Assertions.assertEquals(expected, Parser.parseRecord(audit).getAccessor().getSourceProgram());
    }

    @ParameterizedTest(name = "HOST-NAME ''{0}'', MACHINE-NAME ''{1}'' -> ''{2}''")
    @CsvSource(nullValues = "-", value = {
            "host1, machine1, host1",
            "-,     machine1, machine1",
            "-,     -,        ''" })
    public void clientHostNameElseMachineName(String hostName, String machineName, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_CLIENT_LUW, Constants.LUW_HOST_NAME, hostName);
        putIfNotNull(audit, Constants.SECTION_CLIENT_LUW, Constants.LUW_MACHINE_NAME, machineName);

        Assertions.assertEquals(expected, Parser.parseRecord(audit).getAccessor().getClientHostName());
    }

    // ---------------------------------------------------------------------------------------------
    // sentence: verb, file and fields
    // ---------------------------------------------------------------------------------------------

    @ParameterizedTest(name = "CMDCODE ''{0}'', COMMAND-TYPE ''{1}'' -> {2}")
    @CsvSource(nullValues = "-", value = {
            "L3,    -,  L3",
            "S1,    S,  S1", // the command code comes before the command type
            "-,     S,  S",
            "'   ', S,  S",
            "'   ', -,  UNKNOWN",
            "-,     '', UNKNOWN",
            "-,     -,  UNKNOWN" })
    public void verbIsTheCommandCodeElseTheCommandType(String cmdCode, String commandType, String verb) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_REQUEST, Constants.ACBX_CMD_CODE, cmdCode);
        putIfNotNull(audit, Constants.SECTION_GENERAL, Constants.GENERAL_COMMAND_TYPE, commandType);

        Assertions.assertEquals(verb, sentence(audit).getVerb());
    }

    static Stream<Arguments> multipleValues() {
        return Stream.of(
                Arguments.of(List.of("USER1", "USER2"), "USER1"),
                Arguments.of(Arrays.asList(null, " ", " USER2 "), "USER2"), // first value that is not empty
                Arguments.of(List.of(List.of("USER3")), "USER3"),
                Arguments.of(List.of(), ""));
    }

    @ParameterizedTest(name = "{0} -> ''{1}''")
    @MethodSource("multipleValues")
    public void fieldWithSeveralValuesHasTheFirstValue(Object value, String expected) {
        Map<String, Object> audit = command();
        section(audit, Constants.SECTION_CLIENT).put(Constants.ACCESSOR_DB_USER, value);
        section(audit, Constants.SECTION_CLIENT_LUW).put(Constants.LUW_HOST_NAME, value);

        Accessor accessor = Parser.parseRecord(audit).getAccessor();
        Assertions.assertEquals(expected, accessor.getDbUser());
        Assertions.assertEquals(expected, accessor.getClientHostName());
    }

    /** Every field of the auditing server with its section, a value and where the record shows it. */
    static Stream<Arguments> fieldsOfTheirSections() {
        return Stream.of(
                field(Constants.SECTION_GENERAL, Constants.GENERAL_COMMAND_TYPE, "S", r -> sentence(r).getVerb()),
                field(Constants.SECTION_GENERAL, Constants.GENERAL_TIMESTAMP, "2026-11-12T10:27:38",
                        r -> r.getTime().getTimstamp() == millis("2026-11-12T10:27:38")),
                field(Constants.SECTION_REQUEST, Constants.RECORD_SESSION_ID, "01000101", Record::getSessionId),
                field(Constants.SECTION_REQUEST, Constants.ACBX_CMD_CODE, "L3", r -> sentence(r).getVerb()),
                field(Constants.SECTION_REQUEST, Constants.ACBX_DBID, "8171", Record::getDbName),
                field(Constants.SECTION_REQUEST, Constants.ACBX_RSP_CODE, "3", r -> r.getException() != null),
                field(Constants.SECTION_CLIENT, Constants.RECORD_APP_USER_NAME, "TPUSER", Record::getAppUserName),
                field(Constants.SECTION_CLIENT, Constants.ACCESSOR_DB_USER, "NATUSER", r -> r.getAccessor().getDbUser()),
                field(Constants.SECTION_CLIENT, Constants.ACCESSOR_SECURITY_USER, "SECUSER",
                        r -> r.getAccessor().getDbUser()),
                field(Constants.SECTION_CLIENT, Constants.ACCESSOR_SERVER_HOST_NAME, "LPAR1",
                        r -> r.getAccessor().getServerHostName()),
                field(Constants.SECTION_CLIENT, Constants.ACCESSOR_SOURCE_PROGRAM, "NATPROG1",
                        r -> r.getAccessor().getSourceProgram()),
                field(Constants.SECTION_CLIENT_LUW, Constants.LUW_USER_ID, "luwuser", r -> r.getAccessor().getOsUser()),
                field(Constants.SECTION_CLIENT_LUW, Constants.LUW_PROGRAM_NAME, "program.exe",
                        r -> r.getAccessor().getSourceProgram()),
                field(Constants.SECTION_CLIENT_LUW, Constants.LUW_HOST_NAME, "host1",
                        r -> r.getAccessor().getClientHostName()),
                field(Constants.SECTION_CLIENT_LUW, Constants.LUW_MACHINE_NAME, "machine1",
                        r -> r.getAccessor().getClientHostName()),
                field(Constants.SECTION_CLIENT_LUW, Constants.LUW_OPERATING_SYSTEM_NAME, "Linux",
                        r -> r.getAccessor().getClientOs()),
                field(Constants.SECTION_BUFFERS, Constants.BUFFER_FORMAT_BUFFER, "AA.", r -> sentence(r).getFields()),
                field(Constants.SECTION_SOURCE, Constants.SOURCE_DATABASE_ID, "17010", Record::getDbName),
                field(Constants.SECTION_SOURCE, Constants.SOURCE_SENDER, "AUDIT", r -> r.getAccessor().getServiceName()),
                field(Constants.SECTION_SOURCE, Constants.SOURCE_FILE_NAME, "EMPL",
                        r -> sentence(r).getObjects().isEmpty() ? null : sentence(r).getObjects().getFirst().getName()),
                field(Constants.SECTION_SOURCE, Constants.SOURCE_COMMIT_TIME, "2026-11-11T14:34:21",
                        r -> r.getTime().getTimstamp() == millis("2026-11-11T14:34:21")));
    }

    private static Arguments field(String section, String key, String value, Function<Record, Object> shown) {
        return Arguments.of(section, key, value, shown);
    }

    @ParameterizedTest(name = "{1} in {0}")
    @MethodSource("fieldsOfTheirSections")
    public void fieldIsMappedFromItsSection(String section, String key, String value, Function<Record, Object> shown) {
        Map<String, Object> audit = command();
        section(audit, section).put(key, value);

        Assertions.assertNotEquals(shown.apply(Parser.parseRecord(command())), shown.apply(Parser.parseRecord(audit)),
                key + " is mapped from " + section);
    }

    @ParameterizedTest(name = "{1} not in {0}")
    @MethodSource("fieldsOfTheirSections")
    public void fieldOfOtherSectionsIsIgnored(String section, String key, String value, Function<Record, Object> shown) {
        Map<String, Object> audit = command();
        for (String other : SECTIONS) {
            if (!other.equals(section)) {
                section(audit, other).put(key, value);
            }
        }
        Map<String, Object> inOwnSection = command();
        section(inOwnSection, section).put(key, value);

        Assertions.assertNotEquals(shown.apply(Parser.parseRecord(inOwnSection)), shown.apply(Parser.parseRecord(audit)),
                key + " is read only from " + section);
    }

    @Test
    public void fieldIsReadOnlyFromItsOwnSection() {
        Map<String, Object> audit = command();
        section(audit, Constants.SECTION_BUFFERS).put(Constants.ACBX_CMD_CODE, "E1");
        section(audit, Constants.SECTION_GENERAL).put(Constants.GENERAL_COMMAND_TYPE, "S");
        section(audit, Constants.SECTION_REQUEST).put(Constants.LUW_USER_ID, "requestuser");
        section(audit, Constants.SECTION_CLIENT_LUW).put(Constants.LUW_USER_ID, "luwuser");

        Record record = Parser.parseRecord(audit);

        Assertions.assertEquals("S", sentence(record).getVerb());
        Assertions.assertEquals("luwuser", record.getAccessor().getOsUser());
    }

    static Stream<Arguments> formatBuffers() {
        return Stream.of(
                Arguments.of("AA,AE.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of("AA,8,A,AE,20,A", List.of("PERSONNEL-ID", "NAME")), // without final period
                // in order and unique; lengths, formats, literals and edit masks are no fields
                Arguments.of("AJ,20,A, AA,8,A,1X,'lit',A-1,AB1-N,AA,8,A,B, 5,U,AJ",
                        List.of("CITY", "PERSONNEL-ID", "AB")),
                Arguments.of("AB,AC.", List.of("AB", "AC")), // no long names in the GFFT
                // edit masks follow the format
                Arguments.of("AA,10,U,E1,AE,20,A,E15.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of("AA,E1.", List.of("PERSONNEL-ID", "E1")), // field E1, no format before
                // field ranges: first and last field
                Arguments.of("AA-AE.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of("AA1-AJ3,AB1-N.", List.of("PERSONNEL-ID", "CITY", "AB")),
                Arguments.of("AB-AC.", List.of("AB", "AC")), // range without long names
                Arguments.of("AA-AE,AE,AA.", List.of("PERSONNEL-ID", "NAME")), // unique
                Arguments.of("A-1,AJ.", List.of("CITY")), // no range of fields
                Arguments.of("AA,8,U,e3,AJ", List.of("PERSONNEL-ID", "CITY")), // lower case, without period
                Arguments.of("AA,8,U,E1,E2.", List.of("PERSONNEL-ID", "EMAIL")), // field E2 after the edit mask
                Arguments.of("AA,8,E1.", List.of("PERSONNEL-ID", "E1")), // field E1 after a length
                // E1 to E15 after a format are fields too: with a length after them or a long name
                Arguments.of("AA,8,A,E1,4,U.", List.of("PERSONNEL-ID", "E1")),
                Arguments.of("AA,8,A,E2.", List.of("PERSONNEL-ID", "EMAIL")),
                Arguments.of("AA,8,A,E3,AE.", List.of("PERSONNEL-ID", "NAME")), // E3: edit mask
                Arguments.of("AA,8,U,E16.", List.of("PERSONNEL-ID", "E1")), // no edit mask above E15
                Arguments.of("AA,8,U,E0.", List.of("PERSONNEL-ID", "E0")),
                // a spacing element after the edit mask is no length: E1 stays an edit mask
                Arguments.of("AA,8,U,E1,1X,AE,8,A.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of("AA,8,U,E1,7.2,U.", List.of("PERSONNEL-ID", "E1")), // length with decimals
                Arguments.of("1,'x'.", List.of()),
                // a comma in a literal does not split it: AB and AE in it are no fields
                Arguments.of("AA,'x,AB',AE.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of("AA,'it''s, AB',AE.", List.of("PERSONNEL-ID", "NAME")), // doubled quote
                Arguments.of("AA,'x,AB.", List.of("PERSONNEL-ID")), // literal without end
                // the buffer ends at the first period outside of a literal: old content after it is no field
                Arguments.of("AA,8,A.XYZ,QQ", List.of("PERSONNEL-ID")),
                Arguments.of("AA,8,A.,AE,20,A.", List.of("PERSONNEL-ID")),
                Arguments.of("AA.AE", List.of("PERSONNEL-ID")),
                Arguments.of("AA,'a.b',AE.AJ", List.of("PERSONNEL-ID", "NAME")), // period in a literal
                Arguments.of("AA,7.2,U,AE.AJ", List.of("PERSONNEL-ID", "NAME")), // period in a length
                Arguments.of("AA,8.AE", List.of("PERSONNEL-ID")), // period after a length, no digit after it
                Arguments.of("AA,8.", List.of("PERSONNEL-ID")), // period after a length at the end of the buffer
                Arguments.of("AA,7.2", List.of("PERSONNEL-ID")), // length with decimals at the end, without period
                Arguments.of("", List.of()), // no format buffer: no fields
                // period after a field with an occurrence: the end, even with a digit of old content after it
                Arguments.of("AA,AE1.0,AJ,8,A.", List.of("PERSONNEL-ID", "NAME")),
                Arguments.of(".AA,AE", List.of()));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("formatBuffers")
    public void fieldsOfTheFormatBufferWithTheirLongNames(String formatBuffer, List<String> fields) {
        Map<String, Object> audit = command();
        audit.put(Constants.SECTION_FILE_FIELDS,
                Map.of("AA", "PERSONNEL-ID", "AE", "NAME", "AJ", "CITY", "E2", "EMAIL"));
        section(audit, Constants.SECTION_BUFFERS).put(Constants.BUFFER_FORMAT_BUFFER, formatBuffer);

        Assertions.assertEquals(fields, sentence(audit).getFields());
    }

    /** The input lists every field of the file in fileFields, a field without a long name by its short name. */
    @Test
    public void fieldE1WithoutLongNameIsNoEditMask() {
        Map<String, Object> audit = command();
        audit.put(Constants.SECTION_FILE_FIELDS, Map.of("AA", "PERSONNEL-ID", "E1", "E1"));
        section(audit, Constants.SECTION_BUFFERS).put(Constants.BUFFER_FORMAT_BUFFER, "AA,8,A,E1.");

        Assertions.assertEquals(List.of("PERSONNEL-ID", "E1"), sentence(audit).getFields());
    }

    static Stream<Arguments> fileNames() {
        return Stream.of(
                Arguments.of("EMPL", "EMPL"),
                Arguments.of(" EMPL ", "EMPL"),
                Arguments.of(List.of("", "EMPL"), "EMPL"),
                Arguments.of(17L, "17"),
                Arguments.of("   ", null), // no file name: no object
                Arguments.of(List.of(), null),
                Arguments.of(null, null));
    }

    @ParameterizedTest(name = "fileName {0} -> {1}")
    @MethodSource("fileNames")
    public void fileNameIsTheObjectOfTheSentence(Object fileName, String expected) {
        Map<String, Object> audit = command();
        putIfNotNull(audit, Constants.SECTION_SOURCE, Constants.SOURCE_FILE_NAME, fileName);

        Sentence sentence = sentence(audit);

        if (expected == null) {
            Assertions.assertTrue(sentence.getObjects().isEmpty(), "no object");
        } else {
            Assertions.assertEquals(1, sentence.getObjects().size());
            Assertions.assertEquals(expected, sentence.getObjects().getFirst().getName());
            Assertions.assertEquals("FILE", sentence.getObjects().getFirst().getType());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // response code
    // ---------------------------------------------------------------------------------------------

    static Stream<Arguments> responses() {
        return Stream.of(
                Arguments.of(3L, null, "L1", null, 1L, "Response Code 3(0) received.", "L1 with ISN 1"),
                Arguments.of(" 17 ", 4, "E1", null, "478", "Response Code 17(4) received.", "E1 with ISN 478"),
                Arguments.of(-1L, "x", "L1", null, 2.0d, "Response Code -1(0) received.", "L1 with ISN 2"),
                // without command code: the command type
                Arguments.of(3L, null, null, "L3", 5L, "Response Code 3(0) received.", "L3 with ISN 5"),
                Arguments.of(3L, null, "S1", "S", 5L, "Response Code 3(0) received.", "S1 with ISN 5"),
                // ISN 0, negative, none or no number: a command without ISN
                Arguments.of(145L, 1L, null, null, List.of(1), "Response Code 145(1) received.", "UNKNOWN"),
                Arguments.of(3L, 0L, "S1", null, 0L, "Response Code 3(0) received.", "S1"),
                Arguments.of(3L, 0L, "S1", null, -1L, "Response Code 3(0) received.", "S1"),
                Arguments.of(3L, 0L, "L3", null, "no ISN", "Response Code 3(0) received.", "L3"),
                Arguments.of(3L, 2.5d, "L3", null, 1.5d, "Response Code 3(0) received.", "L3"),
                Arguments.of("3.0", "2.5", "L3", null, "1.5", "Response Code 3(0) received.", "L3"),
                Arguments.of(3L, 0L, "L3", null, null, "Response Code 3(0) received.", "L3"));
    }

    @ParameterizedTest(name = "RSPCODE {0}, RSPSUBCODE {1}, CMDCODE {2}, COMMAND-TYPE {3}, ISN {4} -> {6}")
    @MethodSource("responses")
    public void responseCodeIsAnException(Object rspCode, Object subCode, String cmdCode, String commandType,
            Object isn, String description, String sql) {
        Map<String, Object> audit = command();
        Map<String, Object> request = section(audit, Constants.SECTION_REQUEST);
        request.put(Constants.ACBX_RSP_CODE, rspCode);
        putIfNotNull(audit, Constants.SECTION_REQUEST, Constants.ACBX_RSP_SUB_CODE, subCode);
        putIfNotNull(audit, Constants.SECTION_REQUEST, Constants.ACBX_CMD_CODE, cmdCode);
        putIfNotNull(audit, Constants.SECTION_GENERAL, Constants.GENERAL_COMMAND_TYPE, commandType);
        putIfNotNull(audit, Constants.SECTION_REQUEST, Constants.ACBX_ISN, isn);

        ExceptionRecord exception = Parser.parseRecord(audit).getException();

        Assertions.assertEquals(Constants.SQL_ERROR, exception.getExceptionTypeId());
        Assertions.assertEquals(description, exception.getDescription());
        Assertions.assertEquals(sql, exception.getSqlString());
    }

    static Stream<Object> noResponseCodes() {
        // a fraction is no response code, as number and as text
        return Stream.of("0", " 0 ", "   ", "no number", "1.5", 1.5d, 0.0d, 0L);
    }

    @ParameterizedTest(name = "RSPCODE {0}")
    @MethodSource("noResponseCodes")
    public void noExceptionWithoutResponseCode(Object rspCode) {
        Map<String, Object> audit = command();
        section(audit, Constants.SECTION_REQUEST).put(Constants.ACBX_RSP_CODE, rspCode);

        Assertions.assertNull(Parser.parseRecord(audit).getException());
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private static final List<String> SECTIONS = List.of(Constants.SECTION_SOURCE, Constants.SECTION_GENERAL,
            Constants.SECTION_REQUEST, Constants.SECTION_CLIENT, Constants.SECTION_CLIENT_LUW, Constants.SECTION_BUFFERS);

    private static Map<String, Object> command() {
        Map<String, Object> audit = new HashMap<>();
        for (String section : SECTIONS) {
            audit.put(section, new HashMap<String, Object>());
        }
        audit.put(Constants.SECTION_FILE_FIELDS, Map.of("AA", "PERSONNEL-ID", "AE", "NAME"));
        return audit;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> audit, String key) {
        return (Map<String, Object>) audit.get(key);
    }

    private static void putIfNotNull(Map<String, Object> audit, String section, String key, Object value) {
        if (value != null) {
            section(audit, section).put(key, value);
        }
    }

    private static Sentence sentence(Record record) {
        return record.getData().getConstruct().getSentences().getFirst();
    }

    /** The sentence of the record of the audited command. */
    private static Sentence sentence(Map<String, Object> audit) {
        return sentence(Parser.parseRecord(audit));
    }

    private static void assertCurrentTime(long before, Record record) {
        long millis = record.getTime().getTimstamp();
        Assertions.assertTrue(millis >= before && millis <= System.currentTimeMillis(), "current time: " + millis);
    }

    private static long millis(String isoTime) {
        return LocalDateTime.parse(isoTime).toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    @Test
    public void printableEscapesLineBreaksAndControlCharacters() {
        Assertions.assertEquals("a\\u000a2026-01-01 ERROR forged\\u000d\\u2028\\u0000b",
                Parser.printable("a\n2026-01-01 ERROR forged\r\u2028\u0000b"));
        Assertions.assertEquals("ÄÖü EMPL 1.5", Parser.printable("ÄÖü EMPL 1.5"));
        Assertions.assertNull(Parser.printable(null));
    }
}
