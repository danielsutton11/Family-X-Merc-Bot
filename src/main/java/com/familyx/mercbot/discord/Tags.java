package com.familyx.mercbot.discord;

import com.familyx.mercbot.config.BotProperties;
import net.dv8tion.jda.api.entities.Message;
import org.springframework.stereotype.Component;

import java.util.EnumSet;

/**
 * Role tags for cards that need someone to act: Merc Managers, or a faction's own leader role.
 * Information-only cards aren't tagged, so a tag always means "act now".
 */
@Component
public class Tags {

    /** Lets a message ping the roles it tags (and nothing else). */
    public static final EnumSet<Message.MentionType> ROLES = EnumSet.of(Message.MentionType.ROLE);

    private static volatile long managerRoleId;

    public Tags(BotProperties props) {
        managerRoleId = props.mercManagerRoleId();
    }

    /** "<@&id>" for the Merc Manager role, or "" before startup. */
    public static String managers() {
        return role(managerRoleId == 0 ? null : managerRoleId);
    }

    public static String role(Long roleId) {
        return roleId == null || roleId == 0 ? "" : "<@&" + roleId + ">";
    }
}
