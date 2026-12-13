package com.aether.quests.plugin;

import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.kernel.AetherPlugin;
import com.aether.kernel.ModuleGraph;
import com.aether.extension.ResourceScope;

public final class AetherQuestsPlugin extends AetherPlugin {
    @Override
    protected void installModules(ModuleGraph graph) {
        graph.add("advancement", this::installAdvancement);
    }

    private void installAdvancement(ResourceScope scope) throws Exception {
        saveDefaultConfig();
        var config = ConfigManager.builder().format(YamlFormat.create()).build();
        var messages = MessageBundle.loadDefault(config, getDataPath(), this::getResource,
                getConfig().getString("locale", "zh_CN"), "lang/zh_CN.yml", "lang/en_US.yml");
        messages.setPlugin(this);
        AdvancementModule.install(this, scope, reloader(), AetherServiceHub.forPlugin(this), config, messages);
    }
}
