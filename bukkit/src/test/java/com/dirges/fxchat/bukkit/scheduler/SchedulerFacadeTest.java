package com.dirges.fxchat.bukkit.scheduler;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SchedulerFacadeTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void executesImmediatelyOnlyOnOwningThread(boolean folia) {
        try (var support = mockStatic(FoliaSupport.class); var bukkit = mockStatic(Bukkit.class)) {
            support.when(FoliaSupport::isFolia).thenReturn(folia);
            Plugin plugin = mock(Plugin.class);
            Player player = mock(Player.class);
            Runnable task = mock(Runnable.class);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(!folia);
            bukkit.when(() -> Bukkit.isOwnedByCurrentRegion(player)).thenReturn(folia);
            SchedulerFacade scheduler = new SchedulerFacade(plugin);

            scheduler.executeAtEntity(player, task);

            verify(task).run();
            verifyNoInteractions(player);
            bukkit.verify(Bukkit::getScheduler, never());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void schedulesWhenCalledFromAnotherThreadOrRegion(boolean folia) {
        try (var support = mockStatic(FoliaSupport.class); var bukkit = mockStatic(Bukkit.class)) {
            support.when(FoliaSupport::isFolia).thenReturn(folia);
            Plugin plugin = mock(Plugin.class);
            Player player = mock(Player.class);
            EntityScheduler entityScheduler = mock(EntityScheduler.class);
            BukkitScheduler mainScheduler = mock(BukkitScheduler.class);
            when(player.getScheduler()).thenReturn(entityScheduler);
            bukkit.when(Bukkit::getScheduler).thenReturn(mainScheduler);
            Runnable task = mock(Runnable.class);
            SchedulerFacade scheduler = new SchedulerFacade(plugin);

            scheduler.executeAtEntity(player, task);

            verifyNoInteractions(task);
            if (folia) {
                verify(entityScheduler).run(eq(plugin), any(), isNull());
                verifyNoInteractions(mainScheduler);
            } else {
                verify(mainScheduler).runTask(eq(plugin), any(Runnable.class));
                verifyNoInteractions(entityScheduler);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closedSchedulerDoesNotExecuteOrSchedule(boolean folia) {
        try (var support = mockStatic(FoliaSupport.class); var bukkit = mockStatic(Bukkit.class)) {
            support.when(FoliaSupport::isFolia).thenReturn(folia);
            SchedulerFacade scheduler = new SchedulerFacade(mock(Plugin.class));
            scheduler.close();
            Player player = mock(Player.class);
            Runnable task = mock(Runnable.class);

            scheduler.executeAtEntity(player, task);

            verifyNoInteractions(player, task);
            bukkit.verifyNoInteractions();
        }
    }
}
