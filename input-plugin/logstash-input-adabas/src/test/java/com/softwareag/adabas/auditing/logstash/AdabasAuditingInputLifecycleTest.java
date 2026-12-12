package com.softwareag.adabas.auditing.logstash;

import static com.softwareag.adabas.auditing.logstash.TestSupport.READ_UPDATE;
import static com.softwareag.adabas.auditing.logstash.TestSupport.STREAM;
import static com.softwareag.adabas.auditing.logstash.TestSupport.input;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.softwareag.adabas.collector.sdk.DataObject;
import com.softwareag.adabas.replicatorparser.metadata.FileBasedMetadataRepository;
import com.softwareag.adabas.replicatorparser.metadata.InMemoryMetadataRepository;

import co.elastic.logstash.api.PluginConfigSpec;

/** Tests of the configuration, the life cycle and the message handling of {@link AdabasAuditingInput}. */
public class AdabasAuditingInputLifecycleTest {

    @Test
    public void configSchemaHasAllSettings() {
        AdabasAuditingInput input = input(Map.of());

        Assertions.assertEquals("id", input.getId());
        List<String> names = input.configSchema().stream().map(PluginConfigSpec::name).toList();
        Assertions.assertEquals(List.of("host", "port", "brokerClass", "brokerServer", "brokerService", "user", "token",
                "retryInterval", "retryCount", "waitTime", "receiveLength", "compression", "restURL", "captureFile",
                "metadataPath"), names);
    }

    static Stream<String> numericSettingNames() {
        return Stream.of("port", "retryInterval", "retryCount", "waitTime", "receiveLength", "compression");
    }

    @ParameterizedTest
    @MethodSource("numericSettingNames")
    public void numericSettingMayBeString(String name) {
        // does not fail: every numeric setting is read with numSetting
        Assertions.assertNotNull(input(Map.of(name, " 7 ")));
    }

    @ParameterizedTest
    @MethodSource("numericSettingNames")
    public void numericSettingThatIsNoNumberIsRejected(String name) {
        Assertions.assertThrows(IllegalArgumentException.class, () -> input(Map.of(name, "30s")));
    }

    static Stream<Arguments> settingsOutOfRange() {
        return Stream.of(
                Arguments.of("port", 0L),
                Arguments.of("port", 65536L),
                // would be port 3000 as int
                Arguments.of("port", "4294970296"),
                Arguments.of("receiveLength", 0L),
                Arguments.of("receiveLength", 1L << 31),
                Arguments.of("compression", -1L),
                Arguments.of("compression", 10L),
                Arguments.of("retryCount", -1L),
                Arguments.of("retryInterval", 0L),
                Arguments.of("waitTime", 0L));
    }

    @ParameterizedTest(name = "{0} => {1}")
    @MethodSource("settingsOutOfRange")
    public void numericSettingOutOfRangeIsRejected(String name, Object value) {
        IllegalArgumentException e = Assertions.assertThrows(IllegalArgumentException.class,
                () -> input(Map.of(name, value)));
        Assertions.assertTrue(e.getMessage().contains(name), e.getMessage());
    }

    static Stream<Arguments> settingsInRange() {
        return Stream.of(
                Arguments.of("port", 1L),
                Arguments.of("port", 65535L),
                Arguments.of("receiveLength", 1L),
                Arguments.of("compression", 0L),
                Arguments.of("compression", 9L),
                Arguments.of("retryCount", 0L),
                Arguments.of("retryInterval", 1L),
                Arguments.of("waitTime", 1L));
    }

    @ParameterizedTest(name = "{0} => {1}")
    @MethodSource("settingsInRange")
    public void numericSettingAtTheLimitIsAccepted(String name, Object value) {
        Assertions.assertNotNull(input(Map.of(name, value)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    public void metadataIsInMemoryWithoutPath(String metadataPath) {
        Assertions.assertTrue(
                AdabasAuditingInput.metadataRepository(metadataPath) instanceof InMemoryMetadataRepository);
    }

    @Test
    public void gfftIsKeptAcrossRestartsWithMetadataPath() throws IOException {
        String dir = Files.createTempDirectory("metadata").toString();
        Assertions.assertTrue(AdabasAuditingInput.metadataRepository(dir) instanceof FileBasedMetadataRepository);
        List<byte[]> messages = CaptureFile.read(STREAM);

        // message 0 holds the GFFT
        new AuditMapper(AdabasAuditingInput.metadataRepository(dir)).map(messages.get(0));
        // after a restart, message 1 has no GFFT of its own
        List<DataObject> objects = new AuditMapper(AdabasAuditingInput.metadataRepository(dir)).map(messages.get(1));

        Assertions.assertEquals(1, objects.size());
        Assertions.assertNotNull(objects.getFirst().getList().get(AuditMapper.GENERAL));
        Assertions.assertNull(objects.getFirst().getList().get(AuditMapper.NOT_PARSED));
    }

    @Test
    public void processedMessageIsCapturedAndPassedOn() throws IOException {
        Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        AdabasAuditingInput input = input(Map.of("captureFile", " " + capture + " "));
        input.openCaptureFile();
        byte[] message = Files.readAllBytes(READ_UPDATE);

        List<Map<String, Object>> events = new ArrayList<>();
        input.process(message, events::add);

        Assertions.assertEquals(2, events.size());
        List<byte[]> captured = CaptureFile.read(capture);
        Assertions.assertEquals(1, captured.size());
        Assertions.assertArrayEquals(message, captured.getFirst());
    }

    static Stream<Arguments> captureFilesNotWritten() throws IOException {
        Path file = Files.createTempFile("capture", ".tmp");
        return Stream.of(
                Arguments.of("no capture file", ""),
                Arguments.of("parent is a file", file.resolve("aud.stream").toString()),
                Arguments.of("invalid path", "bad\0name"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("captureFilesNotWritten")
    public void processedMessageIsPassedOnWithoutCapture(String description, String captureFile) throws IOException {
        AdabasAuditingInput input = input(Map.of("captureFile", captureFile));
        input.openCaptureFile(); // none, or cannot be opened: logged only

        List<Map<String, Object>> events = new ArrayList<>();
        input.process(Files.readAllBytes(READ_UPDATE), events::add);

        Assertions.assertEquals(2, events.size());
    }

    @Test
    public void stopBeforeStartDoesNotFail() {
        input(Map.of()).stop();
    }

    /**
     * Without a Broker the input keeps trying to receive until it is stopped, and closes its capture
     * file. Takes some seconds: the input waits 5 s after a Broker error.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void startsAndStopsWithoutBroker() throws Exception {
        Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        Map<String, Object> config = new HashMap<>();
        config.put("host", "localhost");
        config.put("port", 1L); // nothing listens there
        config.put("token", "secret");
        config.put("waitTime", "10");
        config.put("restURL", "http://localhost:8080/metadata/JSON");
        config.put("captureFile", capture.toString());
        config.put("metadataPath", Files.createTempDirectory("metadata").toString());
        List<Map<String, Object>> events = new ArrayList<>();

        startAndStop(input(config), events, 1000);

        Assertions.assertTrue(events.isEmpty());
        Assertions.assertTrue(Files.exists(capture), "capture file is opened");
        Assertions.assertTrue(CaptureFile.read(capture).isEmpty());
    }

    @ParameterizedTest(name = "token \"{0}\"")
    @ValueSource(strings = { "", "secret" })
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void startsWithDefaultsAndStops(String token) throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put("port", 1L);
        config.put("token", token);
        startAndStop(input(config), new ArrayList<>(), 0);
    }

    /** A capture file that cannot be written is closed: the capture stops, the input does not. */
    @ParameterizedTest(name = "close fails: {0}")
    @ValueSource(booleans = { false, true })
    public void captureStopsWhenTheFileCannotBeWritten(boolean closeFails) throws Exception {
        int[] closes = { 0 };
        OutputStream failing = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public void close() throws IOException {
                closes[0]++;
                if (closeFails) {
                    throw new IOException("cannot be closed");
                }
            }
        };
        AdabasAuditingInput input = input(Map.of("captureFile", "unused.stream"));
        setCaptureFile(input, failing);
        byte[] message = Files.readAllBytes(READ_UPDATE);

        List<Map<String, Object>> events = new ArrayList<>();
        input.process(message, events::add);
        input.process(message, events::add); // the capture is stopped: not written again

        Assertions.assertEquals(4, events.size(), "the events are passed on");
        Assertions.assertEquals(1, closes[0], "closed once");
        Field captureFile = AdabasAuditingInput.class.getDeclaredField("captureFile");
        captureFile.setAccessible(true);
        Assertions.assertNull(captureFile.get(input));
    }

    /** Puts a capture file that writes to the stream into the input, as openCaptureFile would. */
    private static void setCaptureFile(AdabasAuditingInput input, OutputStream stream)
            throws ReflectiveOperationException {
        Constructor<CaptureFile> constructor = CaptureFile.class.getDeclaredConstructor(DataOutputStream.class);
        constructor.setAccessible(true);
        Field captureFile = AdabasAuditingInput.class.getDeclaredField("captureFile");
        captureFile.setAccessible(true);
        captureFile.set(input, constructor.newInstance(new DataOutputStream(stream)));
    }

    @Test
    public void dataObjectsAreConvertedToMapsAndLists() {
        DataObject inner = new DataObject("inner");
        inner.put("value", 1L);
        DataObject object = new DataObject("outer");
        object.put("inner", inner);
        object.put("list", List.of(inner, "text"));
        object.put("text", "value");

        HashMap<String, Object> map = AdabasAuditingInput.convertToHashMap(object);

        Assertions.assertEquals(Map.of("value", 1L), map.get("inner"));
        Assertions.assertEquals(List.of(Map.of("value", 1L), "text"), map.get("list"));
        Assertions.assertEquals("value", map.get("text"));
    }

    /** Starts the input in a thread, stops it after {@code runMillis} and checks that the thread ends. */
    private static void startAndStop(AdabasAuditingInput input, List<Map<String, Object>> events, long runMillis)
            throws InterruptedException {
        Thread thread = new Thread(() -> input.start(events::add));
        thread.start();
        Thread.sleep(runMillis);
        input.stop();
        input.awaitStop();
        thread.join(10_000);
        Assertions.assertFalse(thread.isAlive());
    }
}
