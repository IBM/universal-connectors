package com.softwareag.adabas.auditing.logstash;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests of {@link CaptureFile}. */
public class CaptureFileTest {

    private static final byte[] MESSAGE = { 1, 2, 3, 4, 5 };

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = { "aud.stream", "sub/aud.stream", "sub/dir/aud.stream" })
    public void captureFileKeepsMessagesAndOrder(String name) throws IOException {
        Path file = Files.createTempDirectory("capture").resolve(name);
        byte[] empty = {};
        try (CaptureFile capture = CaptureFile.open(file)) {
            capture.write(MESSAGE);
            capture.write(empty);
        }
        try (CaptureFile capture = CaptureFile.open(file)) { // a new capture is appended
            capture.write(MESSAGE);
        }

        List<byte[]> messages = CaptureFile.read(file);
        Assertions.assertEquals(3, messages.size());
        Assertions.assertArrayEquals(MESSAGE, messages.get(0));
        Assertions.assertArrayEquals(empty, messages.get(1));
        Assertions.assertArrayEquals(MESSAGE, messages.get(2));
    }

    @Test
    public void emptyCaptureHasNoMessage() throws IOException {
        Assertions.assertTrue(CaptureFile.read(new ByteArrayInputStream(new byte[0])).isEmpty());
    }

    @Test
    public void missingFileCannotBeRead() throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("missing.stream");

        Assertions.assertThrows(IOException.class, () -> CaptureFile.read(file));
    }

    static Stream<Arguments> captures() {
        return Stream.of(
                Arguments.of("one message", record(MESSAGE), List.of(MESSAGE)),
                Arguments.of("empty message", record(new byte[0]), List.of(new byte[0])),
                Arguments.of("messages in order", concat(record(MESSAGE), record(new byte[] { 9 })),
                        List.of(MESSAGE, new byte[] { 9 })));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("captures")
    public void captureIsReadFromAStream(String description, byte[] content, List<byte[]> expected)
            throws IOException {
        List<byte[]> messages = CaptureFile.read(new ByteArrayInputStream(content));

        Assertions.assertEquals(expected.size(), messages.size());
        for (int i = 0; i < expected.size(); i++) {
            Assertions.assertArrayEquals(expected.get(i), messages.get(i));
        }
    }

    static Stream<Arguments> cutOffCaptures() {
        byte[] complete = record(MESSAGE);
        return Stream.of(
                // Logstash killed while the length was written
                Arguments.of("cut off length", concat(complete, new byte[] { 0, 0 })),
                // Logstash killed while the message was written: length 11, but only 3 bytes follow
                Arguments.of("cut off message", concat(complete, new byte[] { 0, 0, 0, 11, 1, 2, 3 })),
                // the length is not allocated before its bytes come
                Arguments.of("cut off message of the longest length",
                        concat(complete, ByteBuffer.allocate(7).putInt(CaptureFile.MAX_MESSAGE_LENGTH).array())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cutOffCaptures")
    public void cutOffLastMessageIsLeftOut(String description, byte[] content) throws IOException {
        List<byte[]> messages = CaptureFile.read(new ByteArrayInputStream(content));

        Assertions.assertEquals(1, messages.size());
        Assertions.assertArrayEquals(MESSAGE, messages.getFirst());
    }

    @ParameterizedTest(name = "length {0}")
    @ValueSource(ints = { -1, Integer.MIN_VALUE, CaptureFile.MAX_MESSAGE_LENGTH + 1, Integer.MAX_VALUE })
    public void invalidLengthIsRejected(int length) {
        byte[] content = concat(record(MESSAGE), ByteBuffer.allocate(4).putInt(length).array());

        IOException e = Assertions.assertThrows(IOException.class,
                () -> CaptureFile.read(new ByteArrayInputStream(content)));
        Assertions.assertTrue(e.getMessage().contains("after message 1"), e.getMessage());
    }

    /** Messages longer than the former limit of 64 MB are written and read again. */
    @ParameterizedTest(name = "{0} bytes")
    @ValueSource(ints = { 0, 1, 64 * 1024 * 1024, 64 * 1024 * 1024 + 1, 70 * 1024 * 1024 })
    public void messageOfEveryLengthIsReadAgain(int length) throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("aud.stream");
        byte[] message = new byte[length];
        if (length > 0) {
            message[length - 1] = 42;
        }
        try (CaptureFile capture = CaptureFile.open(file)) {
            capture.write(message);
            capture.write(MESSAGE);
        }

        List<byte[]> messages = CaptureFile.read(file);

        Assertions.assertEquals(2, messages.size());
        Assertions.assertArrayEquals(message, messages.get(0));
        Assertions.assertArrayEquals(MESSAGE, messages.get(1));
    }

    static Stream<Arguments> filesOpenedAgain() {
        byte[] complete = record(MESSAGE);
        return Stream.of(
                Arguments.of("empty", new byte[0], new byte[0]),
                Arguments.of("complete", complete, complete),
                Arguments.of("cut off length", concat(complete, new byte[] { 0, 0 }), complete),
                Arguments.of("cut off message", concat(complete, new byte[] { 0, 0, 0, 11, 1, 2, 3 }), complete),
                Arguments.of("length of the longest, cut off", concat(complete, intBytes(CaptureFile.MAX_MESSAGE_LENGTH)),
                        complete));
    }

    /** Opening a capture file again cuts off a last message that is incomplete. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("filesOpenedAgain")
    public void openCutsOffAnIncompleteLastMessage(String description, byte[] content, byte[] expected)
            throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("aud.stream");
        Files.write(file, content);

        CaptureFile.open(file).close();

        Assertions.assertArrayEquals(expected, Files.readAllBytes(file));
    }

    static Stream<Arguments> otherFiles() {
        byte[] complete = record(MESSAGE);
        return Stream.of(
                Arguments.of("text", "not a capture file\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                Arguments.of("too short for a length", new byte[] { 1, 2 }),
                Arguments.of("invalid length", concat(complete, new byte[] { (byte) 0xFF, 0, 0, 0 })),
                Arguments.of("length above the longest", concat(complete, intBytes(Integer.MAX_VALUE))),
                Arguments.of("no complete message", new byte[] { 0, 0, 0, 11, 1, 2, 3 }));
    }

    /** A file that is no capture file is neither cut off nor written: a wrong path does not damage it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("otherFiles")
    public void otherFileIsNotWritten(String description, byte[] content) throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("other.txt");
        Files.write(file, content);

        IOException e = Assertions.assertThrows(IOException.class, () -> CaptureFile.open(file));

        Assertions.assertTrue(e.getMessage().contains("no capture file"), e.getMessage());
        Assertions.assertArrayEquals(content, Files.readAllBytes(file));
    }

    @Test
    public void newFileAndDirectoryCanBeReadByTheOwnerOnly() throws IOException {
        Path dir = Files.createTempDirectory("capture");
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path file = dir.resolve("new").resolve("aud.stream");

        CaptureFile.open(file).close();

        Assertions.assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        Assertions.assertEquals("rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())));
    }

    @Test
    public void existingFileKeepsItsPermissions() throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("aud.stream");
        Assumptions.assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.write(file, record(MESSAGE));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

        CaptureFile.open(file).close(); // written, with a warning

        Assertions.assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = { "rw----r--", "rw-r-----", "rw-------" })
    public void existingFileIsWrittenWhoeverCanReadIt(String permissions) throws IOException {
        Path file = Files.createTempDirectory("capture").resolve("aud.stream");
        Assumptions.assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.write(file, record(MESSAGE));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));

        try (CaptureFile capture = CaptureFile.open(file)) { // with a warning if others can read it
            capture.write(MESSAGE);
        }

        Assertions.assertEquals(2, CaptureFile.read(file).size());
        Assertions.assertEquals(permissions, PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    /**
     * A file system without POSIX permissions (here a zip file, as on Windows): the new directory and file
     * are created without permissions. Only a new file: zipfs rejects NOFOLLOW_LINKS for the channel that
     * checks an existing file.
     */
    @Test
    public void newCaptureFileIsWrittenOnAFileSystemWithoutPosixPermissions() throws IOException {
        Path zip = Files.createTempDirectory("capture").resolve("capture.zip");
        try (FileSystem zipFs = FileSystems.newFileSystem(zip, Map.of("create", "true"))) {
            Assumptions.assumeFalse(zipFs.supportedFileAttributeViews().contains("posix"));
            Path file = zipFs.getPath("sub", "dir", "aud.stream");

            try (CaptureFile capture = CaptureFile.open(file)) {
                capture.write(MESSAGE);
            }

            List<byte[]> messages = CaptureFile.read(file);
            Assertions.assertEquals(1, messages.size());
            Assertions.assertArrayEquals(MESSAGE, messages.getFirst());
        }
    }

    @Test
    public void rootIsNotWritten() throws IOException {
        Path root = Files.createTempDirectory("capture").toAbsolutePath().getRoot();

        IOException e = Assertions.assertThrows(IOException.class, () -> CaptureFile.open(root));

        Assertions.assertTrue(e.getMessage().contains("no regular file"), e.getMessage());
    }

    /** A symbolic link is not followed: it could point to a file the capture must not overwrite. */
    @Test
    public void symbolicLinkIsNotWritten() throws IOException {
        Path dir = Files.createTempDirectory("capture");
        Path target = Files.write(dir.resolve("target.stream"), record(MESSAGE));
        Path link = dir.resolve("aud.stream");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "no symbolic links: " + e);
        }

        IOException e = Assertions.assertThrows(IOException.class, () -> CaptureFile.open(link));

        Assertions.assertTrue(e.getMessage().contains("symbolic link"), e.getMessage());
        Assertions.assertArrayEquals(record(MESSAGE), Files.readAllBytes(target));
    }

    @Test
    public void directoryIsNotWritten() throws IOException {
        Path dir = Files.createTempDirectory("capture");

        IOException e = Assertions.assertThrows(IOException.class, () -> CaptureFile.open(dir));

        Assertions.assertTrue(e.getMessage().contains("no regular file"), e.getMessage());
    }

    @Test
    public void lengthOfTheMaximumIsRead() throws IOException {
        byte[] content = ByteBuffer.allocate(4).putInt(CaptureFile.MAX_MESSAGE_LENGTH).array();

        // cut off after the length: left out, but not rejected
        Assertions.assertTrue(CaptureFile.read(new ByteArrayInputStream(content)).isEmpty());
    }

    private static byte[] intBytes(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    private static byte[] record(byte[] message) {
        return ByteBuffer.allocate(4 + message.length).putInt(message.length).put(message).array();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        return ByteBuffer.allocate(first.length + second.length).put(first).put(second).array();
    }
}
