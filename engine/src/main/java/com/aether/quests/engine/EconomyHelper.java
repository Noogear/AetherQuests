package com.aether.quests.engine;

import com.aether.runtime.hub.AetherServices;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Class-presence guarded bridge to optional {@code aether-economy} ledger SPI. */
final class EconomyHelper {
    private static final boolean PRESENT = isClassPresent("com.aether.economy.ledger.EconomyLedgerService");

    record CurrencyCheck(@Nullable String currencyKey, BigDecimal amount) {}

    private EconomyHelper() {}

    static boolean isAvailable() {
        return PRESENT;
    }

    static boolean hasAll(Plugin host, Player player, List<CurrencyCheck> checks) {
        if (checks.isEmpty()) return true;
        if (!PRESENT) return false;
        return Bridge.hasAll(host, player, checks);
    }

    static boolean deductAll(Plugin host, Player player, List<CurrencyCheck> checks, UUID txId, String reason) {
        if (checks.isEmpty()) return true;
        if (!PRESENT) return false;
        return Bridge.deductAll(host, player, checks, txId, reason);
    }

    private static boolean isClassPresent(String name) {
        try {
            Class.forName(name, false, EconomyHelper.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    private static final class Bridge {
        private static final AetherServices.ServiceRef<com.aether.economy.ledger.EconomyLedgerService> LEDGER_REF =
                AetherServices.watch(com.aether.economy.ledger.EconomyLedgerService.class);

        private static @Nullable com.aether.economy.ledger.EconomyLedgerService resolveLedger(Plugin host) {
            var ledger = LEDGER_REF.get();
            if (ledger != null) return ledger;
            if (Bukkit.getServer() == null && host.getServer() != null) {
                return host.getServer().getServicesManager().load(com.aether.economy.ledger.EconomyLedgerService.class);
            }
            return null;
        }

        private static @Nullable com.aether.economy.ledger.CurrencySpec resolveCurrency(
                com.aether.economy.ledger.EconomyLedgerService ledger,
                @Nullable String currencyKey
        ) {
            if (currencyKey == null || currencyKey.isBlank()) {
                return ledger.currencies().primary();
            }
            return ledger.currencies().find(currencyKey.trim()).orElse(null);
        }

        private static @Nullable Map<com.aether.economy.ledger.CurrencySpec, Long> aggregate(
                com.aether.economy.ledger.EconomyLedgerService ledger,
                List<CurrencyCheck> checks
        ) {
            var totals = new LinkedHashMap<com.aether.economy.ledger.CurrencySpec, Long>();
            for (CurrencyCheck check : checks) {
                var spec = resolveCurrency(ledger, check.currencyKey());
                if (spec == null) return null;
                long minor;
                try {
                    minor = check.amount().movePointRight(spec.scale()).longValueExact();
                } catch (ArithmeticException overflow) {
                    return null;
                }
                if (minor <= 0L) return null;
                try {
                    totals.merge(spec, minor, Math::addExact);
                } catch (ArithmeticException overflow) {
                    return null;
                }
            }
            return totals;
        }

        static boolean hasAll(Plugin host, Player player, List<CurrencyCheck> checks) {
            var ledger = resolveLedger(host);
            if (ledger == null) return false;
            var totals = aggregate(ledger, checks);
            if (totals == null) return false;
            var account = com.aether.economy.ledger.AccountId.player(player.getUniqueId());
            for (var entry : totals.entrySet()) {
                if (ledger.balanceMinor(account, entry.getKey().id()) < entry.getValue()) return false;
            }
            return true;
        }

        static boolean deductAll(Plugin host, Player player, List<CurrencyCheck> checks, UUID txId, String reason) {
            var ledger = resolveLedger(host);
            if (ledger == null) return false;
            var totals = aggregate(ledger, checks);
            if (totals == null || totals.isEmpty()) return false;
            UUID playerId = player.getUniqueId();
            var playerAccount = com.aether.economy.ledger.AccountId.player(playerId);
            var sink = com.aether.economy.ledger.AccountId.taxSink("aether-quests");
            var legs = new ArrayList<com.aether.economy.ledger.LedgerLeg>(totals.size() * 2);
            for (var entry : totals.entrySet()) {
                var spec = entry.getKey();
                long minor = entry.getValue();
                legs.add(new com.aether.economy.ledger.LedgerLeg(playerAccount, spec.id(), -minor, true, spec.maxBalanceMinor()));
                legs.add(new com.aether.economy.ledger.LedgerLeg(sink, spec.id(), minor, false, Long.MAX_VALUE));
            }
            var receipt = ledger.executeAtomic(new com.aether.economy.ledger.MultiLegTransfer(
                    txId,
                    com.aether.economy.ledger.TxChannel.ADMIN,
                    host.getName(),
                    playerId,
                    legs,
                    false,
                    reason
            ));
            return receipt.success();
        }
    }
}
