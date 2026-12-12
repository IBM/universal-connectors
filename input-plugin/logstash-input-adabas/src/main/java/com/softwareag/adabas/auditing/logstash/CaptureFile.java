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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * File with the raw Broker messages in the order they were received, to replay the stream of AUD in
 * tests. Every message is stored as its length (4 bytes, big endian) followed by its bytes. A new
 * capture is appended to an existing capture file.
 *
 * <p>
 * The messages hold the audit data unchanged, with the values of the fields of the audited records.
 * A new file, and a directory created for it, can therefore be read by its owner only (on file systems
 * with POSIX permissions); a symbolic link and a file that is no capture file are not written.
 */
public final class CaptureFile implements Closeable {

    private static final Logger logger = LogManager.getLogger(CaptureFile.class);

    /**
     * Longest message: the longest byte array of the JVM, so that every message that Broker delivers
     * can be written and read again. A message is read in parts as its bytes come, so that the length
     * in a file of another format does not allocate memory that the file does not hold.
     */
    static final int MAX_MESSAGE_LENGTH = Integer.MAX_VALUE - 8;

    /** Permissions of a new capture file and of a new directory for it: its owner only. */
    private static final Set<PosixFilePermission> OWNER_FILE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------");

    private final DataOutputStream out;

    private CaptureFile(final DataOutputStream out) {
        this.out = out;
    }

    /**
     * Opens the file for appending, creating it and its directory if needed: a new file with the
     * permissions {@code rw-------}, a new directory with {@code rwx------}, where the file system has
     * POSIX permissions. An existing file that others can read is written all the same, with a warning.
     *
     * @param file the capture file
     * @return the open capture file, to be closed by the caller
     * @throws IOException if the file or its directory cannot be created or opened, if the file is a
     *                     symbolic link or no regular file, or if it is not empty and no capture file
     */
    public static CaptureFile open(final Path file) throws IOException {
        final Path dir = file.toAbsolutePath().getParent();
        final boolean posix = isPosix(dir != null ? existingAncestor(dir) : file.toAbsolutePath());
        if (dir != null && !Files.isDirectory(dir)) {
            if (posix) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY));
            } else {
                Files.createDirectories(dir);
            }
        }
        if (Files.isSymbolicLink(file)) {
            throw new IOException("Capture file " + file + " is a symbolic link");
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Capture file " + file + " is no regular file");
            }
            warnIfOthersCanRead(file, posix);
            truncateCutOffMessage(file);
        } else if (posix) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_FILE));
        }
        return new CaptureFile(new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS))));
    }

    private static boolean isPosix(final Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix")
                && Files.getFileAttributeView(path, PosixFileAttributeView.class) != null;
    }

    /** The path itself, else its nearest parent that exists. */
    private static Path existingAncestor(final Path path) {
        Path existing = path;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        return existing != null ? existing : path;
    }

    private static void warnIfOthersCanRead(final Path file, final boolean posix) throws IOException {
        if (!posix) {
            return;
        }
        final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        if (permissions.contains(PosixFilePermission.GROUP_READ) || permissions.contains(PosixFilePermission.OTHERS_READ)) {
            logger.warn("Capture file {} holds the audit data and can be read by others ({}); "
                    + "restrict it to its owner", file, PosixFilePermissions.toString(permissions));
        }
    }

    /**
     * Cuts off a last message that is incomplete (Logstash was killed or a write failed while it was
     * written), so that the messages appended next are not read as part of it. A file of another
     * format, with an invalid message length or without one complete message, is left as it is and is
     * not written: the length is no proof of the format, since every length up to
     * {@link #MAX_MESSAGE_LENGTH} is valid, so only a file that starts with complete messages is taken
     * for a capture file.
     *
     * @throws IOException if the file cannot be read or written, or is not empty and no capture file
     */
    private static void truncateCutOffMessage(final Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            final long size = channel.size();
            final ByteBuffer header = ByteBuffer.allocate(Integer.BYTES);
            long position = 0;
            while (position < size) {
                header.clear();
                if (size - position < Integer.BYTES) {
                    break;
                }
                channel.read(header, position);
                header.flip();
                final int length = header.getInt();
                if (length < 0 || length > MAX_MESSAGE_LENGTH) {
                    throw new IOException("File " + file + " is no capture file: invalid message length " + length
                            + " at byte " + position + "; it is not written");
                }
                if (position + Integer.BYTES + length > size) {
                    break;
                }
                position += Integer.BYTES + length;
            }
            if (position == 0 && size > 0) {
                throw new IOException("File " + file + " is no capture file: it does not start with a complete "
                        + "message; it is not written");
            }
            if (position < size) {
                logger.warn("Capture file {} ends with a cut off message of {} bytes, which is removed", file,
                        size - position);
                channel.truncate(position);
            }
        }
    }

    /**
     * Appends one message and flushes it, so that the file is complete when Logstash is killed.
     *
     * @param message the Broker message, unchanged
     * @throws IOException if the file cannot be written
     */
    public void write(final byte[] message) throws IOException {
        if (message.length > MAX_MESSAGE_LENGTH) {
            throw new IOException("Message of " + message.length + " bytes is longer than " + MAX_MESSAGE_LENGTH
                    + " bytes and cannot be read again");
        }
        out.writeInt(message.length);
        out.write(message);
        out.flush();
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    /**
     * Reads all messages of the file.
     *
     * @param file the capture file
     * @return the messages in the order they were received
     * @throws IOException if the file cannot be read or has an invalid message length
     */
    public static List<byte[]> read(final Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return read(in);
        }
    }

    /**
     * Reads all messages of the stream. A last message that is cut off, because Logstash was killed
     * while it was written, is left out with a warning.
     *
     * @param stream the content of a capture file; not closed
     * @return the messages in the order they were received
     * @throws IOException if the stream cannot be read or has an invalid message length
     */
    public static List<byte[]> read(final InputStream stream) throws IOException {
        final DataInputStream in = new DataInputStream(new BufferedInputStream(stream));
        final List<byte[]> messages = new ArrayList<>();
        while (true) {
            final byte[] header = in.readNBytes(Integer.BYTES);
            if (header.length < Integer.BYTES) {
                if (header.length > 0) {
                    logger.warn("Capture ends with a cut off message length after message {}", messages.size());
                }
                return messages;
            }
            final int length = ByteBuffer.wrap(header).getInt();
            if (length < 0 || length > MAX_MESSAGE_LENGTH) {
                throw new IOException("Invalid message length " + length + " after message " + messages.size());
            }
            final byte[] message = in.readNBytes(length); // grows with the bytes read, see MAX_MESSAGE_LENGTH
            if (message.length < length) {
                logger.warn("Capture ends with a cut off message of {} bytes after message {}", length,
                        messages.size());
                return messages;
            }
            messages.add(message);
        }
    }
}
