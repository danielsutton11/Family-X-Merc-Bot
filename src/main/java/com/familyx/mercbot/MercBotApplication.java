package com.familyx.mercbot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MercBotApplication {

    public static void main(String[] args) {
        SpringApplication.run(MercBotApplication.class, args);
    }
}
