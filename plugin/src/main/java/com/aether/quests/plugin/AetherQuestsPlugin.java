package com.aether.quests.plugin;

import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.runtime.hub.AetherServiceHub;
import org.bukkit.plugin.java.JavaPlugin;

public final class AetherQuestsPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        if (!AetherServiceHub.validateEnvironment(this)) return;
        saveDefaultConfig();
        var config = ConfigManager.builder().format(YamlFormat.create()).build();
        var messages = MessageBundle.loadDefault(config, getDataPath(), this::getResource,
                getConfig().getString("locale", "zh_CN"), "lang/zh_CN.yml", "lang/en_US.yml");
        messages.setPlugin(this);
        try {
            AdvancementModule.install(this, AetherServiceHub.forPlugin(this), config, messages);
        } catch (Exception error) {
            AetherServiceHub.closePluginScope(this);
            throw new IllegalStateException("Cannot enable AetherQuests", error);
        }
    }

    @Override
    public void onDisable() {
        AetherServiceHub.closePluginScope(this);
    }
}
