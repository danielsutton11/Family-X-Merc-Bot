package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.ClaimService;
import com.familyx.mercbot.board.ClaimService.Kind;
import com.familyx.mercbot.discord.AutoDismiss;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Panels;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import org.springframework.stereotype.Component;

/**
 * Claim on a board row (scope doc 5.4). The answer is private and closes itself; the board
 * redraws straight away so everyone sees the claimer's name.
 */
@Component
public class ClaimHandler implements InteractionHandler {

    private final ClaimService claims;
    private final BoardService boards;

    public ClaimHandler(ClaimService claims, BoardService boards) {
        this.claims = claims;
        this.boards = boards;
    }

    @Override
    public String action() {
        return "claim";
    }

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        if ("held".equals(id.sub())) {
            long target = id.longArg(0);
            if (!claims.holds(user, target)) {
                event.reply("Someone already holds this claim.").setEphemeral(true)
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
                return;
            }
            // The claimer pressing their own name gives the claim up straight away.
            ClaimService.Result r = claims.unclaim(user, target);
            if (r.kind() == Kind.CLAIMED) {
                Thread.ofVirtual().start(boards::refresh);
            }
            event.replyEmbeds(new EmbedBuilder().setColor(r.kind() == Kind.CLAIMED ? Panels.GOOD : Panels.WARN)
                            .setTitle(r.title()).setDescription(r.text()).build())
                    .setEphemeral(true).queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            return;
        }
        if ("drop".equals(id.sub())) {
            ClaimService.Result r = claims.unclaim(user, id.longArg(0));
            if (r.kind() == Kind.CLAIMED) {
                Thread.ofVirtual().start(boards::refresh);
            }
            event.editMessage(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setReplace(true)
                            .setEmbeds(new EmbedBuilder().setColor(r.kind() == Kind.CLAIMED ? Panels.GOOD : Panels.WARN)
                                    .setTitle(r.title()).setDescription(r.text()).build()).build())
                    .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            return;
        }
        if (!"take".equals(id.sub())) {
            event.reply("Someone already holds this claim.").setEphemeral(true)
                    .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            return;
        }
        long targetId = id.longArg(0);
        event.deferReply(true).queue();
        ClaimService.Result r = claims.claim(event.getUser().getIdLong(), targetId);
        if (r.kind() == Kind.CLAIMED) {
            Thread.ofVirtual().start(boards::refresh);
        }
        String body = r.text() + (r.warnings().isEmpty() ? "" : "\n\n" + String.join("\n", r.warnings()));
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(r.kind() == Kind.CLAIMED ? (r.warnings().stream().anyMatch(w -> w.startsWith("🔴"))
                        ? Panels.BAD : Panels.GOOD) : r.kind() == Kind.BLOCKED ? Panels.BAD : Panels.WARN)
                .setTitle(r.title())
                .setDescription(body);
        var edit = new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setEmbeds(eb.build());
        if (r.kind() == Kind.CLAIMED) {
            edit.setComponents(ActionRow.of(unclaimButton(targetId))); // changed your mind? give it back
        }
        event.getHook().editOriginal(edit.build())
                .queue(done -> AutoDismiss.after(event.getHook(),
                        r.kind() == Kind.CLAIMED ? AutoDismiss.REPORT : AutoDismiss.SHORT));
    }

    private static Button unclaimButton(long targetId) {
        return Button.danger(CustomId.of("claim", "drop", targetId), "Unclaim").withEmoji(Emoji.fromUnicode("↩️"));
    }
}
