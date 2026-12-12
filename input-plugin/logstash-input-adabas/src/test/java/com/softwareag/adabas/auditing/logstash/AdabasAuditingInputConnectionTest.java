package com.softwareag.adabas.auditing.logstash;

import static com.softwareag.adabas.auditing.logstash.TestSupport.READ_UPDATE;
import static com.softwareag.adabas.auditing.logstash.TestSupport.input;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.softwareag.adabas.replicatorparser.metadata.InMemoryMetadataRepository;
import com.softwareag.entirex.aci.Broker;
import com.softwareag.entirex.aci.BrokerException;
import com.softwareag.entirex.aci.BrokerMessage;
import com.softwareag.entirex.aci.BrokerService;
import com.softwareag.entirex.aci.UnitofWork;

/** Tests of how {@link AdabasAuditingInput} connects, retries and handles each message, with a {@link FakeConnection}. */
public class AdabasAuditingInputConnectionTest {

    private final FakeConnection connection = new FakeConnection();
    private final List<Map<String, Object>> events = new ArrayList<>();
    private byte[] message;

    @BeforeEach
    public void readMessage() throws IOException {
        message = Files.readAllBytes(READ_UPDATE); // two audited commands
    }

    @Test
    public void receivesAndCommitsEveryMessage() {
        connection.receives.add(message);
        connection.receives.add(FakeConnection.TIMEOUT);
        connection.receives.add(message);

        run(Map.of());

        Assertions.assertEquals(1, connection.openCalls);
        Assertions.assertEquals(4, events.size());
        Assertions.assertEquals(2, connection.commits);
        Assertions.assertEquals(0, connection.backouts);
    }

    /** Logstash does not restart a Java input that ends, so the input does not give up after the retry count. */
    @ParameterizedTest(name = "{0} failed attempt(s), retryCount {1}")
    @CsvSource({ "0, 2", "1, 2", "2, 2", "7, 2", "3, 0" })
    public void connectsAfterFailedAttempts(int failedAttempts, long retryCount) {
        for (int i = 0; i < failedAttempts; i++) {
            connection.opens.add(new IOException("refused"));
        }
        connection.receives.add(message);

        run(Map.of("retryCount", retryCount));

        Assertions.assertEquals(failedAttempts + 1, connection.openCalls);
        Assertions.assertEquals(2, events.size());
        Assertions.assertTrue(connection.closes >= failedAttempts, "a failed attempt is closed");
    }

    /** Receive errors in a row beyond the retry count connect again; a message or timeout resets the count. */
    static Stream<Arguments> receiveErrors() {
        IOException lost = new IOException("lost");
        return Stream.of(
                Arguments.of("single error keeps the connection", List.of(lost, "message"), 1L, 1, 2),
                Arguments.of("errors in a row connect again", List.of(lost, lost, "message"), 1L, 2, 2),
                Arguments.of("errors counted in a row only", List.of(lost, FakeConnection.TIMEOUT, lost), 1L, 1, 0),
                Arguments.of("errors up to the retry count", List.of(lost, lost, "message"), 2L, 1, 2),
                Arguments.of("retry count 0 connects again after every error", List.of(lost, "message", lost), 0L, 3,
                        2));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("receiveErrors")
    public void receiveErrorsConnectAgainAfterTheRetryCount(String description, List<Object> receives,
            long retryCount, int openCalls, int eventCount) {
        for (Object receive : receives) {
            connection.receives.add("message".equals(receive) ? message : receive);
        }

        run(Map.of("retryCount", retryCount));

        Assertions.assertEquals(openCalls, connection.openCalls);
        Assertions.assertEquals(eventCount, events.size());
    }

    @Test
    public void inputKeepsConnectingAgain() {
        connection.receives.add(new IOException("lost"));
        connection.receives.add(message);
        connection.opens.add("connected");
        connection.opens.add(new IOException("refused"));
        connection.opens.add(new IOException("refused"));

        run(Map.of("retryCount", 0L));

        Assertions.assertEquals(4, connection.openCalls);
        Assertions.assertEquals(2, events.size());
    }

    @Test
    public void messageThatCannotBeProcessedIsGivenBackAndReceivedAgain() {
        connection.receives.add(message);
        int[] calls = { 0 };
        Consumer<Map<String, Object>> consumer = event -> {
            if (calls[0]++ == 0) {
                throw new IllegalStateException("queue full");
            }
            events.add(event);
        };

        run(Map.of(), consumer);

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(1, connection.commits);
        Assertions.assertEquals(2, events.size(), "both commands of the message received again");
    }

    @Test
    public void messageGivenBackIsCapturedOnce() throws IOException {
        java.nio.file.Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        connection.receives.add(message);
        connection.commitResults.add(new IOException("lost"));
        Map<String, Object> settings = new HashMap<>();
        settings.put("captureFile", capture.toString());

        run(settings);

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(1, CaptureFile.read(capture).size());
    }

    @Test
    public void messageReceivedAgainAfterOthersIsCapturedAgain() throws IOException {
        java.nio.file.Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        connection.receives.add(message);
        connection.receives.add(Files.readAllBytes(TestSupport.READS));
        connection.receives.add(message);

        run(Map.of("captureFile", capture.toString()));

        Assertions.assertEquals(3, CaptureFile.read(capture).size());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void errorGivesTheMessageBackAndEndsTheInput() throws InterruptedException {
        connection.receives.add(message);
        AdabasAuditingInput input = input(Map.of(), connection);

        Assertions.assertThrows(StackOverflowError.class, () -> input.start(event -> {
            throw new StackOverflowError();
        }));

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(0, connection.commits);
        Assertions.assertTrue(connection.closes >= 1);
        input.awaitStop(); // does not block
    }

    @Test
    public void messageThatCannotBeCommittedIsGivenBack() {
        connection.receives.add(message);
        connection.commitResults.add(new IOException("lost"));

        run(Map.of());

        Assertions.assertEquals(2, connection.commits);
        Assertions.assertEquals(1, connection.backouts);
    }

    /** Events of the messages of a unit, each passed on once, as one mapper gives them. */
    private static int eventsOf(byte[]... messages) {
        AuditMapper mapper = new AuditMapper(new InMemoryMetadataRepository());
        int count = 0;
        for (byte[] m : messages) {
            count += AdabasAuditingInput.toEvents(mapper, m).size();
        }
        return count;
    }

    @Test
    public void unitThatCannotBeCommittedIsReceivedAgainWithoutDuplicates() throws IOException {
        java.nio.file.Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        byte[] reads = Files.readAllBytes(TestSupport.READS);
        connection.unitSize = 2;
        connection.receives.add(message);
        connection.receives.add(reads);
        connection.commitResults.add(new IOException("lost"));

        run(Map.of("captureFile", capture.toString()));

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(2, connection.commits);
        Assertions.assertEquals(eventsOf(message, reads), events.size(), "no event passed on twice");
        Assertions.assertEquals(2, CaptureFile.read(capture).size(), "no message captured twice");
    }

    @Test
    public void unitGivenBackPassesOnTheEventsOfTheFailedMessageOnly() throws IOException {
        byte[] reads = Files.readAllBytes(TestSupport.READS);
        connection.unitSize = 2;
        connection.receives.add(message);
        connection.receives.add(reads);
        int[] calls = { 0 };
        Consumer<Map<String, Object>> consumer = event -> {
            if (calls[0]++ == 2) { // first event of the second message
                throw new IllegalStateException("queue full");
            }
            events.add(event);
        };

        run(Map.of(), consumer);

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(1, connection.commits);
        Assertions.assertEquals(eventsOf(message, reads), events.size(), "events of the first message once");
    }

    @Test
    public void anotherMessageAfterABackoutIsCapturedAndPassedOn() throws IOException {
        java.nio.file.Path capture = Files.createTempDirectory("capture").resolve("aud.stream");
        byte[] reads = Files.readAllBytes(TestSupport.READS);
        connection.receives.add(message);
        connection.commitResults.add(new IOException("lost"));
        BrokerConnection sendsAnother = new DelegatingConnection(connection) {
            @Override
            public void backout() throws Exception {
                connection.backout();
                connection.receives.clear(); // Broker sends another message instead
                connection.receives.add(reads);
            }
        };
        AdabasAuditingInput input = input(Map.of("captureFile", capture.toString()), sendsAnother);
        connection.whenDone = input::stop;

        input.start(events::add);

        Assertions.assertEquals(2, CaptureFile.read(capture).size());
        Assertions.assertEquals(eventsOf(message, reads), events.size());
    }

    /** The new parser after a backout is given the committed message with the begin of the transaction. */
    @Test
    public void transactionContinuedInAUnitGivenBackIsParsed() throws IOException {
        byte[] begin = TestSupport.transactionBegin();
        byte[] continued = TestSupport.transactionContinued();
        connection.receives.add(begin);
        connection.receives.add(continued);
        int eventsOfBegin = eventsOf(begin);
        int[] calls = { 0 };
        Consumer<Map<String, Object>> consumer = event -> {
            if (calls[0]++ == eventsOfBegin) { // first event of the continuation: its unit is given back
                throw new IllegalStateException("queue full");
            }
            events.add(event);
        };

        run(Map.of(), consumer);

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(2, connection.commits);
        for (Map<String, Object> event : events) {
            Assertions.assertFalse(TestSupport.section(event, AdabasAuditingInput.EVENT_FIELD)
                    .containsKey(AdabasAuditingInput.PARSE_ERROR), "not parsed: " + event);
        }
        Assertions.assertEquals(eventsOf(begin, continued), events.size());
    }

    /** AUD sends the records of the update in two messages: the command is passed on with the second. */
    @ParameterizedTest(name = "{0} record(s) of A1 in the first message")
    @ValueSource(ints = { 1, 2, 3 })
    public void commandContinuedInTheNextMessageIsPassedOnOnce(int records) throws IOException {
        byte[][] messages = TestSupport.commandSplit(records);
        connection.receives.add(messages[0]);
        connection.receives.add(FakeConnection.TIMEOUT); // the command waits for the next message
        connection.receives.add(messages[1]);

        run(Map.of());

        Assertions.assertEquals(2, connection.commits);
        Assertions.assertEquals(List.of("L6", "A1"), commandCodes(events));
        Map<String, Object> update = TestSupport.section(events.get(1), AdabasAuditingInput.EVENT_FIELD);
        for (String section : List.of(AuditMapper.DATA, AuditMapper.BEFORE, AuditMapper.BUFFERS)) {
            Assertions.assertTrue(update.containsKey(section), section + " of A1");
        }
    }

    @ParameterizedTest(name = "{0} record(s) of A1 in the first message")
    @ValueSource(ints = { 1, 2, 3 })
    public void commandKeptBackIsPassedOnWhenTheInputStops(int records) throws IOException {
        connection.receives.add(TestSupport.commandSplit(records)[0]);

        run(Map.of());

        Assertions.assertEquals(1, connection.commits);
        Assertions.assertEquals(List.of("L6", "A1"), commandCodes(events));
        Map<String, Object> update = TestSupport.section(events.get(1), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertEquals(records >= 2, update.containsKey(AuditMapper.DATA));
    }

    /**
     * The message that completes a command kept back is given back: the new parser knows the command
     * again from the committed message before, and the command is passed on complete and once.
     */
    @Test
    public void commandContinuedInAMessageGivenBackIsPassedOnComplete() throws IOException {
        byte[][] messages = TestSupport.commandSplit(1);
        connection.receives.add(messages[0]);
        connection.receives.add(messages[1]);
        int[] calls = { 0 };
        Consumer<Map<String, Object>> consumer = event -> {
            if (calls[0]++ == 1) { // the completed A1, with the second message
                throw new IllegalStateException("queue full");
            }
            events.add(event);
        };

        run(Map.of(), consumer);

        Assertions.assertEquals(1, connection.backouts);
        Assertions.assertEquals(2, connection.commits);
        Assertions.assertEquals(List.of("L6", "A1"), commandCodes(events));
        Map<String, Object> update = TestSupport.section(events.get(1), AdabasAuditingInput.EVENT_FIELD);
        Assertions.assertTrue(update.containsKey(AuditMapper.BEFORE), "A1 completed after the backout");
    }

    /**
     * A transaction continued over more messages than the parser state keeps: after a backout the
     * continuation cannot be parsed again, until a message begins a transaction again.
     */
    @ParameterizedTest(name = "limit {0} bytes, parse error after the backout: {1}")
    @CsvSource({ "67108864, false", "100, true" })
    public void transactionLongerThanTheParserStateIsNotRestored(long limit, boolean parseError) throws IOException {
        byte[] begin = TestSupport.transactionBegin();
        byte[] continued = TestSupport.transactionContinued();
        // begin and continuation committed, the continuation again given back
        connection.receives.add(begin);
        connection.receives.add(continued);
        connection.receives.add(continued);
        int eventsBefore = eventsOf(begin, continued);
        int[] calls = { 0 };
        Consumer<Map<String, Object>> consumer = event -> {
            if (calls[0]++ == eventsBefore) {
                throw new IllegalStateException("queue full");
            }
            events.add(event);
        };
        AdabasAuditingInput input = input(Map.of(), connection);
        input.maxParserStateBytes(limit);
        connection.whenDone = input::stop;

        input.start(consumer);

        Assertions.assertEquals(1, connection.backouts);
        boolean anyParseError = events.stream()
                .map(event -> TestSupport.section(event, AdabasAuditingInput.EVENT_FIELD))
                .anyMatch(audit -> audit.containsKey(AdabasAuditingInput.PARSE_ERROR));
        Assertions.assertEquals(parseError, anyParseError);
    }

    @Test
    public void commandKeptBackThatCannotBePassedOnIsLoggedOnly() throws IOException {
        AdabasAuditingInput input = input(Map.of(), connection);
        input.process(TestSupport.commandSplit(1)[0], events::add);

        input.emitPending(event -> {
            throw new IllegalStateException("pipeline stopped");
        });
        input.emitPending(events::add); // passed on once only, even if that failed

        Assertions.assertEquals(List.of("L6"), commandCodes(events));
    }

    /**
     * At least once: the input stops before the unit of the message is complete, so the message is not
     * committed and Broker sends it again after the restart; the command kept back (A1) is passed on
     * anyway, rather than lost, and is passed on again then.
     */
    @Test
    public void commandKeptBackIsPassedOnAtStopEvenIfItsMessageIsNotCommitted() throws IOException {
        byte[] first = TestSupport.commandSplit(1)[0];
        connection.unitSize = 2;
        connection.receives.add(first);
        AdabasAuditingInput input = input(Map.of(), connection);
        connection.whenDone = input::stop;

        input.start(events::add);

        Assertions.assertEquals(0, connection.commits);
        Assertions.assertEquals(List.of("L6", "A1"), commandCodes(events));

        List<Map<String, Object>> afterRestart = new ArrayList<>();
        FakeConnection again = new FakeConnection();
        again.receives.add(first); // sent again by Broker
        AdabasAuditingInput restarted = input(Map.of(), again);
        again.whenDone = restarted::stop;

        restarted.start(afterRestart::add);

        Assertions.assertEquals(List.of("L6", "A1"), commandCodes(afterRestart));
    }

    private static List<String> commandCodes(List<Map<String, Object>> events) {
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> event : events) {
            Map<String, Object> audit = TestSupport.section(event, AdabasAuditingInput.EVENT_FIELD);
            codes.add((String) TestSupport.section(audit, AuditMapper.REQUEST).get("CMDCODE"));
        }
        return codes;
    }

    @Test
    public void errorOfBackoutIsLoggedOnly() {
        BrokerConnection failingBackout = new DelegatingConnection(connection) {
            @Override
            public void backout() throws Exception {
                connection.backout();
                throw new IOException("lost");
            }
        };
        connection.receives.add(message);
        connection.commitResults.add(new IOException("lost"));
        AdabasAuditingInput input = input(Map.of(), failingBackout);
        connection.whenDone = input::stop;

        input.start(events::add);

        Assertions.assertEquals(1, connection.backouts);
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void stopEndsTheWaitForTheNextAttempt() throws Exception {
        for (int i = 0; i < 10; i++) {
            connection.opens.add(new IOException("refused"));
        }
        AdabasAuditingInput input = input(Map.of("retryInterval", 600L), connection);
        Thread thread = new Thread(() -> input.start(events::add));
        thread.start();
        while (connection.openCalls == 0) {
            Thread.sleep(10);
        }

        input.stop();
        input.awaitStop();
        thread.join(5_000);

        Assertions.assertFalse(thread.isAlive());
        Assertions.assertEquals(1, connection.openCalls);
    }

    @Test
    public void stopBeforeStartDoesNotConnect() {
        connection.receives.add(message); // not received
        AdabasAuditingInput input = input(Map.of(), connection);

        input.stop();
        input.start(events::add);

        Assertions.assertEquals(0, connection.openCalls, "no logon at Broker after stop()");
        Assertions.assertEquals(0, connection.receiveCalls);
        Assertions.assertTrue(events.isEmpty());
    }

    @Test
    public void stopDuringAnAttemptEndsWithoutRetry() {
        AdabasAuditingInput[] input = new AdabasAuditingInput[1];
        BrokerConnection stoppedWhileOpening = new DelegatingConnection(connection) {
            @Override
            public void open() throws Exception {
                connection.open();
                input[0].stop();
                throw new IOException("closed by stop");
            }
        };
        input[0] = input(Map.of(), stoppedWhileOpening);

        input[0].start(events::add);

        Assertions.assertEquals(1, connection.openCalls);
    }

    @Test
    public void receiveErrorAfterStopEndsTheInput() {
        AdabasAuditingInput[] input = new AdabasAuditingInput[1];
        BrokerConnection stoppedWhileReceiving = new DelegatingConnection(connection) {
            @Override
            public byte[] receive() throws Exception {
                input[0].stop();
                throw new IOException("closed by stop");
            }
        };
        input[0] = input(Map.of("retryCount", 0L), stoppedWhileReceiving);

        input[0].start(events::add);

        Assertions.assertEquals(1, connection.openCalls, "no attempt to connect again");
    }

    @Test
    public void stopWhileConnectingAgainEndsTheInput() {
        AdabasAuditingInput[] input = new AdabasAuditingInput[1];
        BrokerConnection stoppedWhileConnectingAgain = new DelegatingConnection(connection) {
            @Override
            public void open() throws Exception {
                connection.open();
                if (connection.openCalls == 2) {
                    input[0].stop();
                    throw new IOException("closed by stop");
                }
            }
        };
        connection.receives.add(new IOException("lost"));
        connection.receives.add(message); // not received any more
        input[0] = input(Map.of("retryCount", 0L), stoppedWhileConnectingAgain);

        input[0].start(events::add);

        Assertions.assertEquals(2, connection.openCalls);
        Assertions.assertTrue(events.isEmpty());
    }

    @Test
    public void connectionIsClosedWhenTheInputEnds() {
        run(Map.of());

        Assertions.assertTrue(connection.closes >= 1);
    }

    @Test
    public void interruptEndsTheWait() {
        connection.receives.add(new IOException("lost"));
        AdabasAuditingInput input = input(Map.of("retryInterval", 600L), connection);
        Thread.currentThread().interrupt();
        try {
            input.start(events::add);
        } finally {
            Assertions.assertTrue(Thread.interrupted(), "interrupt is kept");
        }
        Assertions.assertEquals(2, connection.receiveCalls + connection.openCalls);
    }

    @Test
    public void entireXConnectionHasNoMessageBeforeOpen() {
        EntireXConnection entireX = new EntireXConnection("localhost", 1, "user", "token", "class/server/service",
                "1s", 100);

        Assertions.assertEquals("localhost:1 class/server/service", entireX.name());
        Assertions.assertThrows(IllegalStateException.class, entireX::receive);
        Assertions.assertDoesNotThrow(() -> {
            entireX.commit();
            entireX.backout();
            entireX.close();
            entireX.close();
        });
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void entireXConnectionWithoutBrokerCannotBeOpened() {
        EntireXConnection entireX = new EntireXConnection("localhost", 1, "user", "token", "class/server/service",
                "1s", 100);

        Assertions.assertThrows(BrokerException.class, entireX::open);
        Assertions.assertDoesNotThrow(entireX::close);
    }

    /**
     * The unit is committed only when its last message is received; a commit that fails keeps the unit
     * of work, so that the backout gives it back to Broker.
     */
    @ParameterizedTest(name = "status {0}, commit fails: {1} -> commits {2}, backouts {3}")
    @CsvSource(nullValues = "-", value = {
            "RECV_ONLY,   false, 1, 0",
            "RECV_LAST,   false, 1, 0",
            "RECV_LAST,   true,  1, 1",
            "RECV_ONLY,   true,  1, 1",
            "RECV_FIRST,  false, 0, 1",
            "RECV_MIDDLE, false, 0, 1",
            "-,           false, 0, 1" })
    public void entireXUnitIsCommittedWithItsLastMessage(String status, boolean commitFails, int commits,
            int backouts) throws Exception {
        EntireXConnection entireX = entireX();
        ScriptedUnit unit = new ScriptedUnit(status, commitFails ? new IllegalStateException("connection lost") : null);
        setUnit(entireX, unit);

        if (commitFails) {
            Assertions.assertThrows(IllegalStateException.class, entireX::commit);
        } else {
            Assertions.assertEquals(commits == 1, entireX.commit());
        }
        entireX.backout();
        entireX.backout(); // the unit is given back once

        Assertions.assertEquals(commits, unit.commits);
        Assertions.assertEquals(backouts, unit.backouts);
        Assertions.assertFalse(entireX.commit(), "nothing left to commit");
    }

    static Stream<Arguments> entireXReceives() throws ReflectiveOperationException {
        byte[] message = { 1, 2, 3 };
        return Stream.of(
                Arguments.of("message", new BrokerMessage(message), null, message),
                Arguments.of("no message", null, null, null),
                // no message within the wait time
                Arguments.of("timeout", null, brokerException("0074", "0074"), null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("entireXReceives")
    public void entireXReceiveReturnsTheMessageOrNone(String description, BrokerMessage received,
            BrokerException failure, byte[] expected) throws Exception {
        EntireXConnection entireX = entireX();
        ScriptedUnit unit = new ScriptedUnit("RECV_ONLY", null, received, failure);
        setField(entireX, "service", unit.service());
        setUnit(entireX, unit);

        Assertions.assertArrayEquals(expected, entireX.receive());
        Assertions.assertEquals(1, unit.receives);
    }

    @ParameterizedTest(name = "error class {0}, code {1}")
    @CsvSource({ "0074, 0000", "0000, 0074", "0013, 0315", "0074, 0075" })
    public void entireXReceiveErrorThatIsNoTimeoutIsThrown(String errorClass, String errorCode) throws Exception {
        EntireXConnection entireX = entireX();
        BrokerException failure = brokerException(errorClass, errorCode);
        ScriptedUnit unit = new ScriptedUnit("RECV_ONLY", null, null, failure);
        setField(entireX, "service", unit.service());
        setUnit(entireX, unit);

        Assertions.assertSame(failure, Assertions.assertThrows(BrokerException.class, entireX::receive));
    }

    /** The first receive starts a unit of work of the service; without Broker the receive fails. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void entireXReceiveStartsAUnitOfWork() throws Exception {
        EntireXConnection entireX = entireX();
        setField(entireX, "service", new BrokerService(new Broker("localhost:1", "user"), "class/server/service"));

        Assertions.assertThrows(BrokerException.class, entireX::receive);
        Assertions.assertNotNull(getField(entireX, "uow"), "unit of work kept for the next receive");
    }

    /** Close deregisters, logs off and disconnects: each step is tried, even if one before fails. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void entireXCloseTriesEveryStep() throws Exception {
        EntireXConnection entireX = entireX();
        Broker broker = new Broker("localhost:1", "user"); // nothing listens there: deregister and logoff fail
        setField(entireX, "broker", broker);
        setField(entireX, "service", new BrokerService(broker, "class/server/service"));
        setUnit(entireX, new ScriptedUnit("RECV_ONLY", null));

        Assertions.assertDoesNotThrow(entireX::close);

        for (String field : List.of("broker", "service", "uow")) {
            Assertions.assertNull(getField(entireX, field), field + " is released");
        }
        Assertions.assertThrows(IllegalStateException.class, entireX::receive);
    }

    private static EntireXConnection entireX() {
        return new EntireXConnection("localhost", 1, "user", "token", "class/server/service", "10s", 100);
    }

    /** Puts the unit of work into the connection, as if a message of it was received. */
    private static void setUnit(EntireXConnection entireX, UnitofWork unit) throws ReflectiveOperationException {
        setField(entireX, "uow", unit);
    }

    private static void setField(EntireXConnection entireX, String name, Object value)
            throws ReflectiveOperationException {
        Field field = EntireXConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(entireX, value);
    }

    private static Object getField(EntireXConnection entireX, String name) throws ReflectiveOperationException {
        Field field = EntireXConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(entireX);
    }

    /** A Broker error of the class and code, each four digits, as Broker reports it. */
    private static BrokerException brokerException(String errorClass, String errorCode)
            throws ReflectiveOperationException {
        Constructor<BrokerException> constructor = BrokerException.class.getDeclaredConstructor(String.class,
                String.class, String.class, String.class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(errorClass, errorCode, "test error", "", "");
    }

    /** A unit of work with a fixed status that counts receives, commits and backouts; no Broker is called. */
    private static final class ScriptedUnit extends UnitofWork {
        private final BrokerService service;
        private final String status;
        private final RuntimeException commitFailure;
        private final BrokerMessage received;
        private final BrokerException receiveFailure;
        int receives;
        int commits;
        int backouts;

        ScriptedUnit(String status, RuntimeException commitFailure) {
            this(status, commitFailure, null, null);
        }

        ScriptedUnit(String status, RuntimeException commitFailure, BrokerMessage received,
                BrokerException receiveFailure) {
            this(new BrokerService(new Broker("localhost:1", "user"), "class/server/service"), status, commitFailure,
                    received, receiveFailure);
        }

        private ScriptedUnit(BrokerService service, String status, RuntimeException commitFailure,
                BrokerMessage received, BrokerException receiveFailure) {
            super(service);
            this.service = service;
            this.status = status;
            this.commitFailure = commitFailure;
            this.received = received;
            this.receiveFailure = receiveFailure;
        }

        BrokerService service() {
            return service;
        }

        @Override
        public BrokerMessage receive() throws BrokerException {
            receives++;
            if (receiveFailure != null) {
                throw receiveFailure;
            }
            return received;
        }

        @Override
        public String getStatus() {
            return status;
        }

        @Override
        public void commitEndConversation() {
            commits++;
            if (commitFailure != null) {
                throw commitFailure;
            }
        }

        @Override
        public void backout() {
            backouts++;
        }
    }

    private void run(Map<String, Object> settings) {
        run(settings, events::add);
    }

    /** Runs the input without pauses until the script of the connection is played. */
    private void run(Map<String, Object> settings, Consumer<Map<String, Object>> consumer) {
        AdabasAuditingInput input = input(settings, connection);
        connection.whenDone = input::stop;
        input.start(consumer);
    }

    /** Passes every call to the fake; a test overrides the call it changes. */
    private static class DelegatingConnection implements BrokerConnection {
        private final BrokerConnection delegate;

        DelegatingConnection(BrokerConnection delegate) {
            this.delegate = delegate;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public void open() throws Exception {
            delegate.open();
        }

        @Override
        public byte[] receive() throws Exception {
            return delegate.receive();
        }

        @Override
        public boolean commit() throws Exception {
            return delegate.commit();
        }

        @Override
        public void backout() throws Exception {
            delegate.backout();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
