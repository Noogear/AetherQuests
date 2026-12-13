package com.aether.quests.plugin;

import com.aether.advancement.AdvancementService;
import com.aether.quests.engine.ProgressModes;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.state.ScopedStateStore;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Objects;

/**
 * Binds the complete §5.4 PlaceholderAPI matrix under the {@code aetherquests} expansion:
 * <ul>
 *   <li>{@code state_<key>} and {@code state_<player|server|island|team>:<key>}</li>
 *   <li>{@code adv_*} (global + owner/tab/tag/node including {@code first_clear_name/at})</li>
 *   <li>{@code chl_*} (global + tier + node)</li>
 *   <li>{@code qst_*} (global + node + pool reset_in)</li>
 *   <li>{@code pinned_*}, {@code rank_*}, {@code top_*}</li>
 * </ul>
 * All lookups strictly read lock-free in-memory snapshots (zero blocking SQL, zero region-thread fallbacks).
 */
final class ProgressPlaceholders {
    private ProgressPlaceholders() {}

    static AutoCloseable bind(
            Plugin host,
            CompiledExpansion expansion,
            ScopedStateStore state,
            ScopeRegistry scopes,
            AdvancementService advancements,
            ProgressModes modes
    ) {
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(expansion, "expansion");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(scopes, "scopes");
        Objects.requireNonNull(advancements, "advancements");
        Objects.requireNonNull(modes, "modes");

        AutoCloseable stateHandle = state.bindPlaceholders(expansion, scopes);
        AutoCloseable advHandle = advancements.bindPlaceholders(host, expansion, "adv_", true);
        AutoCloseable chlHandle = modes.challenges().bindPlaceholders(expansion, ProgressDefinitions.LOCAL_OWNER, "chl_", true);
        AutoCloseable qstHandle = modes.quests().bindPlaceholders(expansion, ProgressDefinitions.LOCAL_OWNER, "qst_", true);
        AutoCloseable globalHandle = modes.bindGlobalPlaceholders(expansion, ProgressDefinitions.LOCAL_OWNER);

        List<AutoCloseable> handles = List.of(globalHandle, qstHandle, chlHandle, advHandle, stateHandle);
        return () -> {
            Exception first = null;
            for (AutoCloseable handle : handles) {
                try {
                    handle.close();
                } catch (Exception error) {
                    if (first == null) first = error;
                }
            }
            if (first != null) throw first;
        };
    }
}
