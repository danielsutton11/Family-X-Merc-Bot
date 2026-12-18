package com.familyx.mercbot.e2e;

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** Pretend clicks: a button or modal event from a user with given roles, recording what the bot answered. */
public final class Clicks {

    /** What the bot answered: boxes it opened, text it replied with. */
    public static final class Answer {
        public final List<Modal> modals = Collections.synchronizedList(new ArrayList<>());
        public final List<String> replies = Collections.synchronizedList(new ArrayList<>());
    }

    private Clicks() {
    }

    public static Member member(long userId, long... roleIds) {
        Member m = DiscordMock.of(Member.class);
        List<Role> roles = new ArrayList<>();
        for (long r : roleIds) {
            Role role = DiscordMock.of(Role.class);
            when(role.getIdLong()).thenReturn(r);
            roles.add(role);
        }
        when(m.getRoles()).thenReturn(roles);
        when(m.getIdLong()).thenReturn(userId);
        return m;
    }

    /** A pick in a select menu: {@code menu} is the list as shown, {@code values} what's ticked in it now. */
    public static net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent select(
            net.dv8tion.jda.api.components.selections.StringSelectMenu menu, java.util.List<String> values,
            long userId, Member member, Answer out) {
        var e = DiscordMock.of(net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent.class);
        User u = DiscordMock.of(User.class);
        when(u.getIdLong()).thenReturn(userId);
        when(u.getId()).thenReturn(Long.toString(userId));
        when(e.getUser()).thenReturn(u);
        when(e.getMember()).thenReturn(member);
        when(e.getComponentId()).thenReturn(menu.getCustomId());
        when(e.getSelectMenu()).thenReturn(menu);
        when(e.getComponent()).thenReturn(menu);
        when(e.getValues()).thenReturn(values);
        record(e, out);
        return e;
    }

    public static ButtonInteractionEvent button(String componentId, long userId, Member member, Answer out) {
        ButtonInteractionEvent e = DiscordMock.of(ButtonInteractionEvent.class);
        User u = DiscordMock.of(User.class);
        when(u.getIdLong()).thenReturn(userId);
        when(u.getId()).thenReturn(Long.toString(userId));
        when(u.getName()).thenReturn("user" + userId);
        when(e.getUser()).thenReturn(u);
        when(e.getMember()).thenReturn(member);
        when(e.getComponentId()).thenReturn(componentId);
        record(e, out);
        doAnswer(inv -> {
            out.modals.add(inv.getArgument(0));
            return DiscordMock.of(net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction.class);
        }).when(e).replyModal(any(Modal.class));
        return e;
    }

    public static ModalInteractionEvent modal(String modalId, long userId, Member member, Map<String, String> values,
                                              Answer out) {
        ModalInteractionEvent e = DiscordMock.of(ModalInteractionEvent.class);
        User u = DiscordMock.of(User.class);
        when(u.getIdLong()).thenReturn(userId);
        when(e.getUser()).thenReturn(u);
        when(e.getMember()).thenReturn(member);
        when(e.getModalId()).thenReturn(modalId);
        when(e.getValue(anyString())).thenAnswer(inv -> {
            String v = values.get((String) inv.getArgument(0));
            if (v == null) {
                return null;
            }
            ModalMapping mm = DiscordMock.of(ModalMapping.class);
            when(mm.getAsString()).thenReturn(v);
            return mm;
        });
        record(e, out);
        return e;
    }

    private static void record(net.dv8tion.jda.api.interactions.callbacks.IReplyCallback e, Answer out) {
        doAnswer(inv -> {
            out.replies.add(inv.getArgument(0));
            return DiscordMock.of(net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class);
        }).when(e).reply(anyString());
    }
}
