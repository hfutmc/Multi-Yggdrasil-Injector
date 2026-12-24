package dev.whisperlyric.multiyggdrasil.injector.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import org.slf4j.Logger;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

@Plugin(
    id = "multi-yggdrasil",
    name = "MultiYggdrasil Injector",
    version = "1.0.3",
    description = "Multi-source Yggdrasil auth companion (requires -javaagent)",
    authors = {"whisperlyric"}
)
public class MultiYggdrasilVelocityPlugin {

    @Inject
    public MultiYggdrasilVelocityPlugin(Logger logger) {
        MultiYggdrasilInjector.setCustomLogHandler(
            line -> logger.info(stripAgentPrefix(line)));
        MultiYggdrasilInjector.setVelocityMode(true);
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
    }

    private static String stripAgentPrefix(String line) {
        if (line.startsWith("[MultiYggdrasilInjector] [")) {
            int end = line.indexOf("] ", 27);
            if (end > 0) return line.substring(end + 2);
        }
        return line;
    }
}
