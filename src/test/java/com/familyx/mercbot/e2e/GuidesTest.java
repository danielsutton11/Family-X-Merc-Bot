package com.familyx.mercbot.e2e;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

/** The PDF guides the bot posts are bundled, and each is a real PDF small enough for Discord. */
class GuidesTest {

    @Test
    void everyGuideIsBundled() throws Exception {
        for (String f : new String[] {"Merc Bot guide - Requesters.pdf", "Merc Bot guide - Mercs.pdf",
                "Merc Bot guide - Faction leaders.pdf", "Merc Bot guide - Merc Managers.pdf",
                "Merc Bot guide - Payments.pdf"}) {
            byte[] b = new ClassPathResource("guides/" + f).getContentAsByteArray();
            assertThat(new String(b, 0, 5)).as(f).isEqualTo("%PDF-");
            assertThat(b.length).as(f).isLessThan(8 * 1024 * 1024);
        }
    }
}
