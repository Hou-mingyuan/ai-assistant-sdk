package com.aiassistant.serviceapp;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class AiAssistantServiceApplication {

    public static void main(String[] args) {
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        if (windows) {
            // Initialize the JDK proxy selector with the user's Windows proxy settings.
            System.getProperties().putIfAbsent("java.net.useSystemProxies", "true");
        }
        SpringApplication application = new SpringApplication(AiAssistantServiceApplication.class);
        if (windows && Boolean.getBoolean("java.net.useSystemProxies")) {
            application.setDefaultProperties(
                    Map.of("spring.http.reactiveclient.connector", "jdk"));
        }
        application.run(args);
    }
}
