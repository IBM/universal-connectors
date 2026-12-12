package com.softwareag.adabas.auditing.logstash;

import static com.softwareag.adabas.auditing.logstash.TestSupport.NO_DATA_IMAGE;
import static com.softwareag.adabas.auditing.logstash.TestSupport.READS;
import static com.softwareag.adabas.auditing.logstash.TestSupport.READ_UPDATE;
import static com.softwareag.adabas.auditing.logstash.TestSupport.STREAMS;
import static com.softwareag.adabas.auditing.logstash.TestSupport.commands;
import static com.softwareag.adabas.auditing.logstash.TestSupport.section;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.logstash.plugins.ConfigurationImpl;

import com.softwareag.adabas.replicatorparser.metadata.InMemoryMetadataRepository;

import co.elastic.logstash.api.PluginConfigSpec;

public class AdabasAuditingInputTest {

    // "URBH" in EBCDIC followed by binary data, as AUD sends it
    private static final byte[] MESSAGE = { (byte) 0xE4, (byte) 0xD9, (byte) 0xC2, (byte) 0xC8, 0, 0, 0, 0x40, 0x7F,
            (byte) 0xFF, 0x00 };

    private final AuditMapper mapper = new AuditMapper(new InMemoryMetadataRepository());

    @Test
    public void mapsOneEventPerAuditedCommand() throws IOException {
        List<Map<String, Object>> commands = commands(mapper, Files.readAllBytes(READ_UPDATE));

        Assertions.assertEquals(2, commands.size());

        Map<String, Object> read = commands.getFirst();
        Assertions.assertEquals("AUDIT", section(read, AuditMapper.SOURCE).get("sender"));
        Assertions.assertEquals(17010, section(read, AuditMapper.SOURCE).get("databaseId"));
        Assertions.assertEquals("EMPL", section(read, AuditMapper.SOURCE).get("fileName"));
        Assertions.assertEquals(0L, section(read, AuditMapper.GENERAL).get("SUB-TYPE"));
        Assertions.assertEquals("2026-11-12T10:27:38.523921", section(read, AuditMapper.GENERAL).get("TIMESTAMP"));
        Assertions.assertEquals("L6", section(read, AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertEquals("01000101", section(read, AuditMapper.REQUEST).get("CMDID"));
        Assertions.assertEquals(478L, section(read, AuditMapper.REQUEST).get("ISN"));
        Assertions.assertEquals("UKSTAD", section(read, AuditMapper.CLIENT).get("SECUID"));
        Assertions.assertFalse(section(read, AuditMapper.CLIENT).containsKey("NATUID"), "blank field is left out");
        // from the buffers record (SUB-TYPE 3) and the data record (SUB-TYPE 1)
        Assertions.assertEquals("AA,8,A,AE,20,A,AJ,20,A.", section(read, AuditMapper.BUFFERS).get("FORMATBUFFER"));
        Assertions.assertEquals("60008339", section(read, AuditMapper.DATA).get("PERSONNEL-ID"));
        Assertions.assertEquals("MADRID", section(read, AuditMapper.DATA).get("CITY"));
        Assertions.assertEquals("PERSONNEL-ID", section(read, AuditMapper.FILE_FIELDS).get("AA"));
        Assertions.assertFalse(read.containsKey(AuditMapper.BEFORE));

        Map<String, Object> update = commands.get(1);
        Assertions.assertEquals("A1", section(update, AuditMapper.REQUEST).get("CMDCODE"));
        Assertions.assertEquals("AA,8,A,AE,20,A,AJ,20,A.", section(update, AuditMapper.BUFFERS).get("FORMATBUFFER"));
        Assertions.assertEquals("60008339", section(update, AuditMapper.BEFORE).get("PERSONNEL-ID"));
        Assertions.assertTrue(update.containsKey(AuditMapper.DATA));
    }

    @Test
    public void mapsMultipleValueAndPeriodicFieldsAsLists() throws IOException {
        Map<String, Object> data = section(commands(mapper, Files.readAllBytes(READ_UPDATE)).getFirst(), AuditMapper.DATA);

        Assertions.assertEquals(List.of("SPA", "", "", "", ""), data.get("LANG"));
        Assertions.assertEquals(5, ((List<?>) data.get("SALARY")).size());
        Assertions.assertEquals("1961-04-08", data.get("BIRTH"));
    }

    @Test
    public void mapsBuffersAndDataOfBaseRecord() throws IOException {
        List<Map<String, Object>> commands = commands(mapper, Files.readAllBytes(READS));

        Assertions.assertEquals(5, commands.size());
        for (Map<String, Object> command : commands) {
            Assertions.assertEquals("L1", section(command, AuditMapper.REQUEST).get("CMDCODE"));
            Assertions.assertTrue(section(command, AuditMapper.BUFFERS).containsKey("FORMATBUFFER"));
            Assertions.assertTrue(command.containsKey(AuditMapper.DATA));
        }
        Assertions.assertEquals("AA,8,A,AB.", section(commands.get(0), AuditMapper.BUFFERS).get("FORMATBUFFER"));
        Assertions.assertEquals("AB.", section(commands.get(2), AuditMapper.BUFFERS).get("FORMATBUFFER"));
    }

    @Test
    public void logstashEventHoldsTheCommand() throws IOException {
        Map<String, Object> event = AdabasAuditingInput.toEvents(mapper, Files.readAllBytes(READ_UPDATE)).getFirst();

        org.logstash.Event logstashEvent = new org.logstash.Event(event);
        Assertions.assertEquals("L6", logstashEvent.getField("[adabas-auditing][request][CMDCODE]"));
        Assertions.assertEquals(List.of("SPA", "", "", "", ""),
                logstashEvent.getField("[adabas-auditing][data][LANG]"));
    }

    @Test
    public void messageThatCannotBeParsedIsPassedWithTheError() {
        List<Map<String, Object>> events = AdabasAuditingInput.toEvents(mapper, MESSAGE);

        Assertions.assertEquals(1, events.size());
        Map<String, Object> error = section(events.getFirst(), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertNotNull(error.get(AdabasAuditingInput.PARSE_ERROR));
        Assertions.assertArrayEquals(MESSAGE,
                Base64.getDecoder().decode((String) error.get(AdabasAuditingInput.MESSAGE)));
    }

    @Test
    public void parsesAfterMessageThatCannotBeParsed() throws IOException {
        AdabasAuditingInput.toEvents(mapper, MESSAGE);

        Assertions.assertEquals(2, commands(mapper, Files.readAllBytes(READ_UPDATE)).size());
    }

    @Test
    public void eventFieldIsTheDefaultSourceOfTheFilter() {
        Assertions.assertEquals("adabas-auditing", AdabasAuditingInput.EVENT_FIELD);
    }

    static Stream<Path> capturedStreams() throws IOException {
        try (Stream<Path> list = Files.list(STREAMS)) {
            return list.filter(Files::isRegularFile).sorted().toList().stream();
        }
    }

    /**
     * Replays a stream captured from a Broker in src/test/resources/streams, message by message in the
     * order AUD sent them: every message is parsed and every audit record has its GFFT.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("capturedStreams")
    public void capturedStreamIsParsed(Path file) throws IOException {
        AuditMapper streamMapper = new AuditMapper(new InMemoryMetadataRepository());
        List<byte[]> messages = CaptureFile.read(file);
        Assertions.assertFalse(messages.isEmpty(), file + " holds no message");

        List<String> failures = new ArrayList<>();
        int commands = 0;
        for (int i = 0; i < messages.size(); i++) {
            for (Map<String, Object> event : AdabasAuditingInput.toEvents(streamMapper, messages.get(i))) {
                Map<String, Object> audit = section(event, AdabasAuditingInput.EVENT_FIELD);
                if (audit.containsKey(AdabasAuditingInput.PARSE_ERROR) || audit.containsKey(AuditMapper.NOT_PARSED)) {
                    failures.add("message " + i + ": " + audit);
                } else if (audit.containsKey(AuditMapper.GENERAL)) {
                    commands++;
                }
            }
        }
        System.out.println(file.getFileName() + ": " + messages.size() + " messages, " + commands
                + " audited commands");
        Assertions.assertTrue(failures.isEmpty(),
                failures.size() + " message(s) not parsed:\n" + String.join("\n", failures));
    }

    @Test
    public void commandWithoutDataImageIsMappedWithoutFileFields() throws IOException {
        List<String> commands = new ArrayList<>();
        for (Map<String, Object> command : commands(mapper, Files.readAllBytes(NO_DATA_IMAGE))) {
            Object cmdCode = section(command, AuditMapper.REQUEST).get("CMDCODE");
            if (!"L1".equals(cmdCode)) {
                commands.add(cmdCode + ":" + section(command, AuditMapper.GENERAL).get("DA-STATUS") + ":"
                        + command.containsKey(AuditMapper.DATA));
                // the long names of the file fields are passed on also without the fields of the file
                Assertions.assertEquals("PERSONNEL-ID", section(command, AuditMapper.FILE_FIELDS).get("AA"),
                        cmdCode + ": " + command.get(AuditMapper.FILE_FIELDS));
            }
        }
        Assertions.assertEquals(List.of("S1:N:false", "S1:N:false", "N1:D:true", "S4:N:false", "E1:D:true"),
                commands);
    }

    static Stream<Arguments> numericSettings() {
        return Stream.of(
                // "${BROKER_PORT}" reaches the plug-in as a string
                Arguments.of(Collections.singletonMap("port", "19999"), 19999L),
                Arguments.of(Collections.singletonMap("port", " 19999 "), 19999L),
                Arguments.of(Collections.singletonMap("port", 19999L), 19999L),
                Arguments.of(Collections.emptyMap(), 3000L));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("numericSettings")
    public void numericSettingAcceptsNumberAndString(Map<String, Object> config, long expected) {
        Assertions.assertEquals(expected,
                AdabasAuditingInput.numSetting(new ConfigurationImpl(config), AdabasAuditingInput.PORT_CONFIG));
    }

    @ParameterizedTest
    @ValueSource(strings = { "abc", "30s", "" })
    public void numericSettingRejectsText(String value) {
        ConfigurationImpl config = new ConfigurationImpl(Collections.singletonMap("port", value));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> AdabasAuditingInput.numSetting(config, AdabasAuditingInput.PORT_CONFIG));
    }

    @ParameterizedTest
    @ValueSource(strings = { "restURL", "metadataPath" })
    public void acceptsFormerRestUrlAndMetadataPathSettings(String name) {
        AdabasAuditingInput input = TestSupport.input(Map.of("restURL", "http://localhost:8080/metadata/JSON"));

        Assertions.assertTrue(input.configSchema().stream().map(PluginConfigSpec::name).anyMatch(name::equals));
    }
}
