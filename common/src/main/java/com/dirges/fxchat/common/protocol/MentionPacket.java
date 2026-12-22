package com.dirges.fxchat.common.protocol;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Optional channel for querying and reporting the current carrier's mention status. */
public sealed interface MentionPacket {
    String CHANNEL = "fxchat:mentions";

    enum Request implements MentionPacket { INSTANCE }

    /** A report about the player carrying this packet. */
    record Status(long revision, boolean mentionable) implements MentionPacket { }

    default byte[] encode() {
        return switch (this) {
            case Request ignored -> new byte[] {0};
            case Status status -> ByteBuffer.allocate(10).put((byte) 1)
                    .putLong(status.revision()).put((byte) (status.mentionable() ? 1 : 0)).array();
        };
    }

    static MentionPacket decode(byte[] data) throws IOException {
        if (data.length != 1 && data.length != 10) {
            throw new IOException("Invalid FXChat mention packet length");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        int type = buffer.get();
        if (type == 0 && !buffer.hasRemaining()) {
            return Request.INSTANCE;
        }
        if (type == 1 && buffer.remaining() == 9) {
            long revision = buffer.getLong();
            byte flag = buffer.get();
            if (flag == 0 || flag == 1) {
                return new Status(revision, flag == 1);
            }
        }
        throw new IOException("Invalid FXChat mention packet");
    }
}
