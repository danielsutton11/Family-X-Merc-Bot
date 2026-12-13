package com.familyx.mercbot.e2e;

import com.familyx.mercbot.dm.DmRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.JDA;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import javax.sql.DataSource;

/** Swaps the outside world for stand-ins: a real test Postgres, a pretend Torn, a pretend BSP and recorded DMs. */
@TestConfiguration
public class E2eConfig {

    @Bean
    @Primary
    DataSource testDataSource() {
        return TestDatabase.dataSource();
    }

    /** Stands in for the Discord connection (JdaConfig is off in the tests). */
    @Bean
    JDA jda() {
        return DiscordMock.jda();
    }

    @Bean
    @Primary
    FakeTorn fakeTorn(ObjectMapper json) {
        return new FakeTorn(json);
    }

    @Bean
    @Primary
    FakeBsp fakeBsp(ObjectMapper json, com.familyx.mercbot.config.BotProperties props) {
        return new FakeBsp(json, props);
    }

    @Bean
    @Primary
    RecordingDms recordingDms(DmRepository tracked) {
        return new RecordingDms(DiscordMock.jda(), tracked);
    }
}
