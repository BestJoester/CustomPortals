package com.joey.customportals.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

@Plugin(
        id = "customportals",
        name = "CustomPortals",
        version = "1.0.0",
        description = "Coordinates cross-server portals between Paper backends.",
        authors = {"Joey"}
)
public class CustomPortalsVelocity {

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private CoordinatorServer coordinator;

    @Inject
    public CustomPortalsVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        try {
            Files.createDirectories(dataDirectory);
        } catch (IOException e) {
            logger.error("Failed to create data directory", e);
            return;
        }

        Path configPath = dataDirectory.resolve("config.properties");
        Properties props = loadOrCreateConfig(configPath);

        String bindHost = props.getProperty("bind-host", "0.0.0.0");
        int bindPort = Integer.parseInt(props.getProperty("bind-port", "25580"));
        String secret = props.getProperty("secret", "");

        if (secret.isEmpty()) {
            logger.error("No 'secret' set in config.properties — refusing to start coordinator for safety.");
            return;
        }

        coordinator = new CoordinatorServer(logger, bindHost, bindPort, secret);
        coordinator.start();
        logger.info("CustomPortals coordinator listening on {}:{}", bindHost, bindPort);
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        if (coordinator != null) {
            coordinator.stop();
        }
    }


    private Properties loadOrCreateConfig(Path path) {
        Properties props = new Properties();
        if (!Files.exists(path)) {
            props.setProperty("bind-host", "0.0.0.0");
            props.setProperty("bind-port", "25580");
            props.setProperty("secret", "");
            try (var out = Files.newOutputStream(path)) {
                props.store(out, "CustomPortals coordinator config. Set 'secret' to a shared "
                        + "string matching each backend's coordinator-secret. Bind to a private "
                        + "interface or firewall the port so only backends can reach it.");
            } catch (IOException e) {
                logger.error("Failed to write default config", e);
            }
            return props;
        }
        try (var in = Files.newInputStream(path)) {
            props.load(in);
        } catch (IOException e) {
            logger.error("Failed to read config", e);
        }
        return props;
    }
}
