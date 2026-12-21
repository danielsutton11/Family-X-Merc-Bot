package com.familyx.mercbot.board;

import com.familyx.mercbot.contract.ContractThreads;
import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.settings.BotSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A "Hit specific user" override that isn't used within the set hours (Settings → Boards, default 2)
 * is removed, and the contract's thread is told so the requester can ask again.
 */
@Component
public class OverrideExpiry {

    private static final Logger log = LoggerFactory.getLogger(OverrideExpiry.class);

    private final TargetRepository targets;
    private final BotSettings settings;
    private final ContractRepository contracts;
    private final ObjectProvider<ContractThreads> threads;
    private final ObjectProvider<ControlPanelService> panels;
    private final ObjectProvider<BoardService> boards;

    public OverrideExpiry(TargetRepository targets, BotSettings settings, ContractRepository contracts,
                          ObjectProvider<ContractThreads> threads, ObjectProvider<ControlPanelService> panels,
                          ObjectProvider<BoardService> boards) {
        this.targets = targets;
        this.settings = settings;
        this.contracts = contracts;
        this.threads = threads;
        this.panels = panels;
        this.boards = boards;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void run() {
        try {
            targets.releaseStaleOneOffs(15); // one-hit members whose override was never added (screen left half way)
            expire();
        } catch (Exception e) {
            log.warn("Override expiry failed: {}", e.getMessage());
        }
    }

    /** Removes the overrides that are too old; returns how many went. */
    public int expire() {
        int hours = settings.overrideExpiryHours();
        List<TargetRepository.ExpiredOverride> gone = targets.expireOverridesAndRelease(hours);
        if (gone.isEmpty()) {
            return 0;
        }
        Map<Long, List<String>> byContract = new LinkedHashMap<>();
        gone.forEach(o -> byContract.computeIfAbsent(o.contractId(), k -> new java.util.ArrayList<>()).add(o.targetName()));
        byContract.forEach((contractId, names) -> {
            var c = contracts.find(contractId).orElse(null);
            if (c == null || !c.open()) {
                return; // finished: nothing to ask again for
            }
            String who = names.stream().map(n -> "**" + n + "**").collect(Collectors.joining(", "));
            try {
                threads.getObject().send(contractId, new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor("CONTRACT " + c.ref())
                        .setTitle("📌  Override removed")
                        .setDescription("The one-off hit on " + who + " wasn't used within " + hours
                                + (hours == 1 ? " hour" : " hours") + ", so " + (names.size() == 1 ? "it's" : "they've")
                                + " been taken off the board.\nUse **Hit specific user** on the control panel to ask again.")
                        .build());
            } catch (Exception e) {
                log.info("Couldn't post the override expiry in {}'s thread: {}", c.ref(), e.getMessage());
            }
            panels.ifAvailable(p -> p.refresh(contractId));
        });
        boards.ifAvailable(BoardService::refresh);
        return gone.size();
    }
}
