package com.labs64.netlicensing.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import com.labs64.netlicensing.gateway.check.CheckCommand;

@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayApplication {

    public static void main(final String[] args) {
        if (args.length > 0 && "check".equals(args[0])) {
            System.exit(CheckCommand.run(args, System.out));
        }
        SpringApplication.run(GatewayApplication.class, args);
    }
}
