package com.labs64.netlicensing.gateway;

import java.util.List;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import com.labs64.netlicensing.gateway.check.CheckCommand;
import com.labs64.netlicensing.gateway.ops.OpsClient;

@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayApplication {

    public static void main(final String[] args) {
        if (args.length > 0 && "check".equals(args[0])) {
            System.exit(CheckCommand.run(args, System.out));
        }
        if (args.length > 0 && "ops".equals(args[0])) {
            System.exit(OpsClient.run(List.of(args).subList(1, args.length), System.out));
        }
        SpringApplication.run(GatewayApplication.class, args);
    }
}
