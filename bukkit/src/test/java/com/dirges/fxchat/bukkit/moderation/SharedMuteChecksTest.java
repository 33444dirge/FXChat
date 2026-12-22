package com.dirges.fxchat.bukkit.moderation;

import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedMuteChecksTest {
    private final UUID id = UUID.randomUUID();
    private final SchedulerFacade scheduler = mock(SchedulerFacade.class);
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final ArrayList<String> warnings = new ArrayList<>();
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement query = mock(PreparedStatement.class);
    private final ResultSet rows = mock(ResultSet.class);
    private final SharedMuteChecks checks = new SharedMuteChecks(scheduler, () -> connection, warnings::add);

    @BeforeEach void setup() throws SQLException {
        doAnswer(call -> tasks.add(call.getArgument(0))).when(scheduler).runAsync(any());
        when(connection.prepareStatement(contains("WHERE player_uuid IN ("))).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.getString("player_uuid")).thenReturn(id.toString());
        when(rows.getString("player_name")).thenReturn("Player");
        when(rows.getString("reason")).thenReturn("test");
        when(rows.getString("muted_by")).thenReturn("Admin");
        when(rows.getLong("muted_at")).thenReturn(1L);
    }

    @Test void joinBeforeStartupChecksVacantBackendAndRechecksAfterRemoval() throws SQLException {
        when(rows.next()).thenReturn(true, false);
        checks.join(id);
        assertTrue(checks.personal(id).pending());
        assertTrue(tasks.isEmpty());
        checks.start();
        tasks.remove().run();
        assertEquals(id, checks.personal(id).record().playerId());
        checks.quit(id);
        assertTrue(checks.personal(id).pending());
        checks.join(id);
        assertTrue(checks.personal(id).pending());
        tasks.remove().run();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
        verify(query, times(2)).setString(1, id.toString());
    }

    @Test void newMuteInvalidatesInFlightClearAndReloadReconcilesRemoval() throws SQLException {
        checks.start();
        checks.join(id);
        when(rows.next()).thenAnswer(call -> {
            checks.changed(id);
            return false;
        }).thenAnswer(call -> {
            assertTrue(checks.personal(id).pending());
            return true;
        }).thenReturn(false);
        tasks.remove().run();
        assertNotNull(checks.personal(id).record());
        checks.refreshAll();
        tasks.remove().run();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
    }

    @Test void resultFromDepartedSessionCannotAuthorizeRejoinedPlayer() throws SQLException {
        checks.start();
        checks.join(id);
        when(rows.next()).thenAnswer(call -> {
            checks.quit(id);
            checks.join(id);
            return false;
        }).thenAnswer(call -> {
            assertTrue(checks.personal(id).pending());
            return true;
        }).thenReturn(false);
        tasks.remove().run();
        assertNotNull(checks.personal(id).record());
        assertTrue(tasks.isEmpty());
    }

    @Test void failureNeverCountsAsNoMute() throws SQLException {
        when(query.executeQuery()).thenThrow(new SQLException("offline"));
        checks.start();
        checks.join(id);
        tasks.remove().run();
        assertTrue(checks.personal(id).pending());
        assertEquals(1, warnings.size());
        assertTrue(tasks.isEmpty());
        verify(connection).close();
    }

    @Test void invalidRecordBlocksOnlyItsOwnerAndCanBeRepaired() throws SQLException {
        UUID other = UUID.randomUUID();
        when(rows.next()).thenReturn(true, false, true, false, false);
        when(rows.getString("reason")).thenReturn("");
        checks.start();
        checks.join(id);
        checks.join(other);
        tasks.remove().run();
        assertTrue(checks.personal(id).pending());
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(other));
        assertEquals(1, warnings.size());
        checks.pollOnline();
        tasks.remove().run();
        assertTrue(checks.personal(id).pending());
        assertEquals(1, warnings.size());
        checks.pollOnline();
        tasks.remove().run();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
    }

    @Test void closeDuringReadDiscardsResultAndReleasesResources() throws SQLException {
        checks.start();
        checks.join(id);
        when(rows.next()).thenAnswer(call -> {
            checks.close();
            return false;
        });
        tasks.remove().run();
        assertTrue(checks.personal(id).pending());
        verify(rows).close();
        verify(query).close();
        verify(connection).close();
        assertTrue(tasks.isEmpty());
    }

    @Test void confirmedMuteCanBeClearedByPeriodicRefreshWhileStillOnline() throws SQLException {
        checks.start();
        checks.join(id);
        when(rows.next()).thenReturn(true, false);
        tasks.remove().run();
        checks.pollOnline();
        assertNotNull(checks.personal(id).record());
        tasks.remove().run();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
    }

    @Test void missedNotificationFromEmptyOriginIsReconciledWithoutPausingChat() throws SQLException {
        checks.start();
        checks.join(id);
        tasks.remove().run();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
        when(rows.next()).thenReturn(true, false);
        checks.pollOnline();
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(id));
        assertEquals(1, tasks.size(), "A clear online player must be rechecked without any notification");
        tasks.remove().run();
        assertEquals(id, checks.personal(id).record().playerId());
    }

    @Test void onlinePollBatchesByUuidAndDoesNoWorkWhenEmpty() throws SQLException {
        checks.start();
        checks.pollOnline();
        assertTrue(tasks.isEmpty());
        UUID[] players = new UUID[257];
        for (int i = 0; i < players.length; i++) {
            players[i] = UUID.randomUUID();
            checks.join(players[i]);
        }
        tasks.remove().run();
        clearInvocations(query);
        checks.pollOnline();
        checks.pollOnline();
        assertEquals(1, tasks.size());
        tasks.remove().run();
        verify(query, times(3)).executeQuery();
        for (UUID player : players) {
            verify(query).setString(anyInt(), eq(player.toString()));
            assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(player));
            checks.quit(player);
        }
        checks.pollOnline();
        assertTrue(tasks.isEmpty());
    }

    @Test void resultsAreMatchedByUuidAndNewerNotificationsWinWithinOneBatch() throws SQLException {
        UUID other = UUID.randomUUID();
        checks.start();
        checks.join(other);
        checks.join(id);
        tasks.remove().run();
        checks.pollOnline();
        when(rows.next()).thenAnswer(call -> {
            checks.changed(other);
            return true;
        }).thenReturn(false).thenAnswer(call -> {
            assertTrue(checks.personal(other).pending());
            assertNotNull(checks.personal(id).record());
            return true;
        }).thenReturn(false);
        when(rows.getString("player_uuid")).thenReturn(id.toString(), other.toString());
        tasks.remove().run();
        assertEquals(id, checks.personal(id).record().playerId());
        assertEquals(other, checks.personal(other).record().playerId());
        assertTrue(tasks.isEmpty());
    }

    @Test void failedBackgroundReadDoesNotPublishPartialResultsOrClearKnownMute() throws SQLException {
        UUID other = UUID.randomUUID();
        checks.start();
        checks.join(id);
        checks.join(other);
        when(rows.next()).thenReturn(true, false);
        tasks.remove().run();
        checks.pollOnline();
        when(rows.getString("player_uuid")).thenReturn(other.toString());
        when(rows.next()).thenReturn(true).thenThrow(new SQLException("lost connection"));
        tasks.remove().run();
        assertNotNull(checks.personal(id).record());
        assertEquals(MuteService.PersonalMute.CLEAR, checks.personal(other));
        assertEquals(1, warnings.size());
    }
}
