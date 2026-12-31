package dev.linkedhardcore.fabric.death;

import dev.linkedhardcore.fabric.net.Protocol;
import dev.linkedhardcore.fabric.net.ProxyMessenger;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DisplayAndEligibilityTest {
    @BeforeAll static void setup() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test void manhuntOnlyCompanionReportsTheRunnerInEitherOrder() {
        var sender = mock(ProxyMessenger.class);
        var listener = new PlayerDeathListener(sender);
        var hunter = mock(ServerPlayer.class);
        var runner = mock(ServerPlayer.class);
        UUID id = UUID.randomUUID();
        listener.afterDeath(hunter, true);
        listener.afterDeath(runner, true);
        verifyNoInteractions(sender);
        sender.preparePlayerDeath(id);
        listener.afterDeath(runner, true);
        listener.afterDeath(hunter, true);
        verify(sender).preparePlayerDeath(id);
        verifyNoMoreInteractions(sender);
        listener.afterDeath(hunter, false);
        verify(sender).sendPlayerDied(hunter);
    }

    @Test void duplicateNamesRenameAndRemovalKeepDistinctRowsAndTimer() {
        Scoreboard board = new Scoreboard();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        DeathCounterDisplay.apply(board, List.of(new Protocol.DeathCounter(a, "same", 1),
            new Protocol.DeathCounter(b, "same", 7)));
        var objective = board.getObjective("lh_deaths");
        assertEquals(3, board.listPlayerScores(objective).size());
        board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("legacy"), objective).set(2);
        var other = board.addObjective("other", ObjectiveCriteria.DUMMY, Component.literal("Other"),
            ObjectiveCriteria.RenderType.INTEGER, false, null);
        board.setDisplayObjective(DisplaySlot.SIDEBAR, other);
        DeathCounterDisplay.apply(board, List.of(new Protocol.DeathCounter(a, "renamed", 3)));
        assertSame(other, board.getDisplayObjective(DisplaySlot.SIDEBAR));
        var rows = board.listPlayerScores(objective);
        assertEquals(2, rows.size());
        assertTrue(rows.stream().anyMatch(e -> e.owner().equals("lh:run_timer")));
        assertTrue(rows.stream().anyMatch(e -> e.owner().equals("lh:" + a) && e.value() == 3
            && e.display().getString().equals("renamed")));
    }

    @Test void foreignObjectiveIsNeverClaimed() {
        Scoreboard board = new Scoreboard();
        var other = board.addObjective("lh_deaths", ObjectiveCriteria.DUMMY, Component.literal("Deaths"),
            ObjectiveCriteria.RenderType.INTEGER, false, null);
        board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("foreign"), other).set(7);
        DeathCounterDisplay.apply(board, List.of());
        assertEquals(1, board.listPlayerScores(other).size());
        assertNull(board.getDisplayObjective(DisplaySlot.SIDEBAR));
    }
}
