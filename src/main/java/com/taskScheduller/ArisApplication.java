package com.taskScheduller;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class ArisApplication {
    public static void main(String[] args) {
        SpringApplication.run(ArisApplication.class, args);
    }
}