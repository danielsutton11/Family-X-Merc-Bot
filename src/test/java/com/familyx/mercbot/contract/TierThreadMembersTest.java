package com.familyx.mercbot.contract;

import com.familyx.mercbot.e2e.E2eTest;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.tier.TierRepository;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Every merc in a tier is put in its "Active contracts" thread, new ones straight away. */
class TierThreadMembersTest extends E2eTest {

    static final long THREAD = 555_001;

    @Autowired RoleSync roleSync;
    @Autowired TierRepository tierRepo;
    @Autowired TierCards cards;
    @Autowired ApplicationEventPublisher events;

    private int tier(String name) {
        return tierRepo.findActive().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow().id();
    }

    @Test
    void theTiersMercsComeFromTheDatabase() {
        merc(2100001, 7100001, "Vexa", 9357, true);
        merc(2100002, 7100002, "Shade", 9357, true);
        Set<Long> everyone = new java.util.HashSet<>();
        tierRepo.findActive().forEach(t -> everyone.addAll(roleSync.holders(t.id())));
        assertThat(everyone).containsExactlyInAnyOrder(7100001L, 7100002L);
        jdbc.sql("UPDATE merc SET status = 'LEFT' WHERE torn_id = 2100002").update();
        assertThat(roleSync.holders(tier("Gold"))).doesNotContain(7100002L);
    }

    @Test
    void onlyThoseNotInTheThreadAreTaggedAndNotAgainForADay() {
        Instant now = Instant.now();
        assertThat(ControlPanelService.missing(Set.of(1L, 2L, 3L, 4L), Set.of(1L, 99L),
                Map.of(3L, now.minus(Duration.ofHours(2)), 4L, now.minus(Duration.ofHours(25))), now))
                .isEqualTo(List.of(2L, 4L));
    }

    @Test
    void aNewMercIsTaggedInTheThreadStraightAway() {
        ThreadChannel thread = Mockito.mock(ThreadChannel.class);
        when(thread.getIdLong()).thenReturn(THREAD);
        MessageCreateAction send = Mockito.mock(MessageCreateAction.class, Answers.RETURNS_SELF);
        when(thread.sendMessage(anyString())).thenReturn(send);
        when(jda.getThreadChannelById(THREAD)).thenReturn(thread);
        cards.setThread(tier("Gold"), THREAD);
        try {
            events.publishEvent(new RoleSync.TierGained(7100009L, Set.of(tier("Gold"))));
            verify(thread).sendMessage("<@7100009>");
            verify(send).setSuppressedNotifications(true);
        } finally {
            when(jda.getThreadChannelById(THREAD)).thenReturn(null);
            jdbc.sql("UPDATE tier SET contracts_thread_id = NULL").update();
        }
    }
}
