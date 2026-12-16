package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.discord.AutoDismiss;

import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.ContractRepository;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import org.springframework.stereotype.Component;

/**
 * The private Help guides: on the request panel (scope doc 4.1) and on a contract's control
 * panel (scope doc 4.4).
 */
@Component
public class HelpHandler implements InteractionHandler {

    private final Panels panels;
    private final ContractRepository contracts;

    public HelpHandler(Panels panels, ContractRepository contracts) {
        this.panels = panels;
        this.contracts = contracts;
    }

    @Override
    public String action() {
        return "help";
    }

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        var embed = "contract".equals(id.sub())
                ? panels.contractHelp(contracts.find(Long.parseLong(id.arg(0)))
                        .map(ContractRepository.Contract::ref).orElse("the contract number"))
                : panels.requestHelp();
        event.replyEmbeds(embed).setEphemeral(true)
                .queue(hook -> AutoDismiss.after(hook, AutoDismiss.READING));
    }
}
