package com.worknai.mobilepay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class MobilepayApplication {
    public static void main(String[] args) {
        SpringApplication.run(MobilepayApplication.class, args);
    }
}
