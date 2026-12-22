package com.dirges.fxchat.common.protocol;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The player directory and confirmed remote mention targets for one backend. */
public record MentionDirectoryPacket(long revision, Map<UUID, String> players, Set<UUID> mentionable) {
    public MentionDirectoryPacket {
        players = Map.copyOf(players);
        mentionable = Set.copyOf(mentionable);
    }
}
