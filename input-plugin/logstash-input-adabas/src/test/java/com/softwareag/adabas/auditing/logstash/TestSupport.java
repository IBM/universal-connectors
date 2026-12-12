package com.softwareag.adabas.auditing.logstash;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.logstash.plugins.ConfigurationImpl;

import co.elastic.logstash.api.Context;

/** Samples and helpers shared by the tests of the input and of {@link AuditMapper}. */
final class TestSupport {

    /** Current AUD layout: L6 read and A1 update of ISN 478, data, before image and buffers in separate records. */
    static final Path READ_UPDATE = Path.of("src/test/resources/samples/aud-17010-7-read-update-20261112.bin");
    /** Older AUD layout: five L1 reads, data and buffers in the base record. */
    static final Path READS = Path.of("src/test/resources/samples/aud-8171-1-reads-20261111.bin");
    /**
     * Messages 0, 19, 20 and 23 of the capture in streams: the GFFT and five L1 reads, then S1, S1 + N1 and
     * S4 + E1. For the commands without data image (S1, S1, S4) AUD writes the file fields in a layout
     * that does not follow the GFFT.
     */
    static final Path NO_DATA_IMAGE = Path.of("src/test/resources/samples/aud-8171-no-data-image.bin");
    static final Path STREAMS = Path.of("src/test/resources/streams");
    /** Captured stream: message 0 holds the GFFT of file 1 of database 8171, the messages after it none. */
    static final Path STREAM = STREAMS.resolve("aud-8171-20261201-1625.stream");

    private TestSupport() {
    }

    /** An input with the settings; the others have their defaults, {@code user} is "user" if not given. */
    static AdabasAuditingInput input(Map<String, Object> settings) {
        return new AdabasAuditingInput("id", new ConfigurationImpl(withUser(settings)), (Context) null);
    }

    /** The settings with the required setting {@code user}, "user" if they do not have it. */
    static Map<String, Object> withUser(Map<String, Object> settings) {
        Map<String, Object> all = new HashMap<>(settings);
        all.putIfAbsent("user", "user");
        return all;
    }

    /**
     * An input with the settings that receives from the connection; without {@code retryInterval} it
     * does not pause, so that the tests do not wait.
     */
    static AdabasAuditingInput input(Map<String, Object> settings, BrokerConnection connection) {
        AdabasAuditingInput input = new AdabasAuditingInput("id", new ConfigurationImpl(withUser(settings)),
                connection);
        if (!settings.containsKey("retryInterval")) {
            input.retryPause(0);
        }
        return input;
    }

    // elements of READ_UPDATE: URBF, URBH, URBT and the records of the read, then URBH, URBT and the
    // records of the update
    private static final int SECOND_URBH = 8320;
    private static final int SECOND_URBT = 8384;
    private static final int SECOND_URBT_END = 8512;

    /** The first part of {@link #READ_UPDATE}: the GFFT and the transaction of the read. */
    static byte[] transactionBegin() throws IOException {
        return Arrays.copyOf(Files.readAllBytes(READ_UPDATE), SECOND_URBH);
    }

    /**
     * The records of the update of {@link #READ_UPDATE} as a continued transaction: its URBT is
     * replaced by a URBC, so that the parser must know the URBT of {@link #transactionBegin()}.
     */
    static byte[] transactionContinued() throws IOException {
        return continuation(SECOND_URBT_END, (int) Files.size(READ_UPDATE));
    }

    /**
     * Where the records of the update (A1) of {@link #READ_UPDATE} start, and where each of them ends:
     * base record (DA-STATUS, BI-STATUS and FB-STATUS {@code I}), data, before image, buffers.
     */
    static final int[] UPDATE_RECORDS = { SECOND_URBT_END, 9472, 10432, 11392, 12368 };

    /**
     * {@link #READ_UPDATE} with the update (A1) split after its first {@code records} records: the
     * first message ends there, the second continues the transaction with the records that follow.
     *
     * @return the two messages
     */
    static byte[][] commandSplit(int records) throws IOException {
        byte[] bytes = Files.readAllBytes(READ_UPDATE);
        int split = UPDATE_RECORDS[records];
        return new byte[][] { Arrays.copyOf(bytes, split), continuation(split, bytes.length) };
    }

    /**
     * The records of {@link #READ_UPDATE} from {@code from} to {@code to} as a continued transaction:
     * the URBH of the update, a URBC and the records.
     */
    static byte[] continuation(int from, int to) throws IOException {
        byte[] bytes = Files.readAllBytes(READ_UPDATE);
        ByteBuffer urbc = ByteBuffer.allocate(0x30); // big endian, EBCDIC
        urbc.put("URBC".getBytes(EBCDIC)).putInt(0x30).put("SUB1    ".getBytes(EBCDIC)).putInt(7).putInt(1)
                .putInt(1).put("Y".getBytes(EBCDIC));
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.write(bytes, SECOND_URBH, SECOND_URBT - SECOND_URBH);
        message.writeBytes(urbc.array());
        message.write(bytes, from, to - from);
        return message.toByteArray();
    }

    private static final Charset EBCDIC = Charset.forName("IBM037");

    /** Message {@code index} of {@link #STREAM}. */
    static byte[] streamMessage(int index) throws IOException {
        return CaptureFile.read(STREAM).get(index);
    }

    /** The audited commands of the events of the message, each the content of {@code adabas-auditing}. */
    static List<Map<String, Object>> commands(AuditMapper mapper, byte[] message) {
        List<Map<String, Object>> commands = new ArrayList<>();
        for (Map<String, Object> event : AdabasAuditingInput.toEvents(mapper, message)) {
            Assertions.assertEquals(List.of(AdabasAuditingInput.EVENT_FIELD), List.copyOf(event.keySet()));
            Map<String, Object> audit = section(event, AdabasAuditingInput.EVENT_FIELD);
            Assertions.assertFalse(audit.containsKey(AdabasAuditingInput.PARSE_ERROR), "not parsed: " + audit);
            commands.add(audit);
        }
        return commands;
    }

    /** The map under the key, which must be one. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> section(Map<String, Object> map, String key) {
        Object section = map.get(key);
        Assertions.assertTrue(section instanceof Map, key + " is no section: " + section);
        return (Map<String, Object>) section;
    }

    /** The IBM store clock value of the time: bit 51 is one microsecond since 1900-01-01. */
    static long stck(LocalDateTime time) {
        return ChronoUnit.MICROS.between(AuditMapper.STCK_EPOCH, time) << 12;
    }
}
