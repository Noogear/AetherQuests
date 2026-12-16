package com.aether.quests.plugin.ui;

import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.PinKind;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.TargetKind;
import com.aether.trigger.scope.ScopeType;
import com.mojang.brigadier.StringReader;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CommandArgumentTest {
    @Test
    void tokenArgumentAcceptsUnquotedNamespacedAndSlashedIdentifiers() throws Exception {
        var type = AdvancementCommandRegistrar.tokenArgument();
        assertEquals("aether:mining_1", type.parse(new StringReader("aether:mining_1 10")));
        assertEquals("npc:elder/talked", type.parse(new StringReader("npc:elder/talked k=v")));
        assertEquals("island:quest:stage_2", type.parse(new StringReader("island:quest:stage_2")));
        assertEquals("npc:quoted value", type.parse(new StringReader("\"npc:quoted value\" rest")));
    }

    @Test
    void parsesAdminStateScopesAndValuesWithColons() {
        var serverGet = AdvancementCommandRegistrar.parseStateArgs("get", "server global_flag");
        assertEquals(ScopeType.SERVER, serverGet.scope().scope());
        assertEquals("global", serverGet.scope().rawSubject());
        assertEquals("global_flag", serverGet.key());

        var playerNameSet = AdvancementCommandRegistrar.parseStateArgs("set", "player:Steve npc:elder/talked true 10m");
        assertEquals(ScopeType.PLAYER, playerNameSet.scope().scope());
        assertEquals("Steve", playerNameSet.scope().rawSubject());
        assertEquals("npc:elder/talked", playerNameSet.key());
        assertEquals("true", playerNameSet.value());
        assertEquals(600_000L, playerNameSet.ttlMillis());

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        var playerUuidAdd = AdvancementCommandRegistrar.parseStateArgs("add", "player:" + uuid + " score 12.5 2h");
        assertEquals(ScopeType.PLAYER, playerUuidAdd.scope().scope());
        assertEquals(uuid, playerUuidAdd.scope().rawSubject());
        assertEquals("score", playerUuidAdd.key());
        assertEquals("12.5", playerUuidAdd.value());
        assertEquals(7_200_000L, playerUuidAdd.ttlMillis());

        var islandClear = AdvancementCommandRegistrar.parseStateArgs("clear", "island:" + uuid + " boss_stage");
        assertEquals(ScopeType.ISLAND, islandClear.scope().scope());
        assertEquals(uuid, islandClear.scope().rawSubject());
        assertEquals("boss_stage", islandClear.key());

        var teamSet = AdvancementCommandRegistrar.parseStateArgs("set", "team:alpha_squad banner \"blue dragon\"");
        assertEquals(ScopeType.TEAM, teamSet.scope().scope());
        assertEquals("alpha_squad", teamSet.scope().rawSubject());
        assertEquals("banner", teamSet.key());
        assertEquals("blue dragon", teamSet.value());

        assertThrows(IllegalArgumentException.class,
                () -> AdvancementCommandRegistrar.parseStateArgs("add", "server count not_a_number"));
        assertThrows(IllegalArgumentException.class,
                () -> AdvancementCommandRegistrar.parseStateArgs("get", "unknown:foo key"));
        assertThrows(IllegalArgumentException.class,
                () -> AdvancementCommandRegistrar.parseStateArgs("get", "server"));
        assertThrows(IllegalArgumentException.class,
                () -> AdvancementCommandRegistrar.parseStateArgs("set", "server key_only"));
    }

    @Test
    void parsesAdminTriggerEmitWithColonsAndKeyValuePairs() {
        var simple = AdvancementCommandRegistrar.parseTriggerEmitArgs("npc:elder/talked");
        assertEquals("npc:elder/talked", simple.signal());
        assertEquals(Map.of(), simple.variables());

        var withVars = AdvancementCommandRegistrar.parseTriggerEmitArgs("sky:boss_kill boss=warden tier=3");
        assertEquals("sky:boss_kill", withVars.signal());
        assertEquals(Map.of("boss", "warden", "tier", "3"), withVars.variables());

        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseTriggerEmitArgs("   "));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseTriggerEmitArgs("bad$signal k=v"));
    }

    @Test
    void parsesUnifiedSubmitArgumentsAcrossAllThreeModes() {
        var bare = AdvancementCommandRegistrar.parseSubmitArgs("wheat_bundle");
        assertNull(bare.kind());
        assertEquals("wheat_bundle", bare.id());
        assertEquals(1, bare.times());

        var bareMax = AdvancementCommandRegistrar.parseSubmitArgs("wheat_bundle max");
        assertNull(bareMax.kind());
        assertEquals("wheat_bundle", bareMax.id());
        assertEquals(0, bareMax.times());

        var prefixedChl = AdvancementCommandRegistrar.parseSubmitArgs("chl:wheat_bundle 5");
        assertEquals(TargetKind.CHL, prefixedChl.kind());
        assertEquals("wheat_bundle", prefixedChl.id());
        assertEquals(5, prefixedChl.times());

        var prefixedQst = AdvancementCommandRegistrar.parseSubmitArgs("qst:daily:supply");
        assertEquals(TargetKind.QST, prefixedQst.kind());
        assertEquals("daily:supply", prefixedQst.id());
        assertEquals(1, prefixedQst.times());

        var prefixedAdv = AdvancementCommandRegistrar.parseSubmitArgs("adv:aether:supplies");
        assertEquals(TargetKind.ADV, prefixedAdv.kind());
        assertEquals("aether:supplies", prefixedAdv.id());
        assertEquals(1, prefixedAdv.times());

        var explicitTwo = AdvancementCommandRegistrar.parseSubmitArgs("qst angler");
        assertEquals(TargetKind.QST, explicitTwo.kind());
        assertEquals("angler", explicitTwo.id());
        assertEquals(1, explicitTwo.times());

        var explicitThree = AdvancementCommandRegistrar.parseSubmitArgs("chl wheat_bundle max");
        assertEquals(TargetKind.CHL, explicitThree.kind());
        assertEquals("wheat_bundle", explicitThree.id());
        assertEquals(0, explicitThree.times());

        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSubmitArgs(""));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSubmitArgs("wheat_bundle 0"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSubmitArgs("qst:"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSubmitArgs("a b c d"));
    }

    @Test
    void parsesPinReferences() {
        assertEquals(PinKind.CLEAR, AdvancementCommandRegistrar.parsePinRef("clear").kind());
        assertEquals(PinKind.CLEAR, AdvancementCommandRegistrar.parsePinRef("CLEAR").kind());

        var adv = AdvancementCommandRegistrar.parsePinRef("adv:aether:mining_1");
        assertEquals(PinKind.ADV, adv.kind());
        assertEquals("aether:mining_1", adv.id());

        var chl = AdvancementCommandRegistrar.parsePinRef("chl:wheat_bundle");
        assertEquals(PinKind.CHL, chl.kind());
        assertEquals("wheat_bundle", chl.id());

        var qst = AdvancementCommandRegistrar.parsePinRef("qst:angler");
        assertEquals(PinKind.QST, qst.kind());
        assertEquals("angler", qst.id());

        var bare = AdvancementCommandRegistrar.parsePinRef("aether:welcome");
        assertEquals(PinKind.ADV_IMPLICIT, bare.kind());
        assertEquals("aether:welcome", bare.id());

        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parsePinRef("adv:"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parsePinRef("  "));
    }

    @Test
    void parsesSetAndAddArgumentsWithAndWithoutObjectiveIndex() {
        var withoutIndex = AdvancementCommandRegistrar.parseSetAddArgs("42.5");
        assertNull(withoutIndex.objectiveIndex());
        assertEquals(42.5, withoutIndex.amount());

        var withIndex = AdvancementCommandRegistrar.parseSetAddArgs("2 15");
        assertEquals(2, withIndex.objectiveIndex());
        assertEquals(15.0, withIndex.amount());

        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSetAddArgs("-1 10"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSetAddArgs("1 2 3"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseSetAddArgs("NaN"));
    }

    @Test
    void parsesResetTailsWithAndWithoutIncludeClaims() {
        var allDefault = AdvancementCommandRegistrar.parseResetTail("");
        assertNull(allDefault.kind());
        assertNull(allDefault.id());
        assertFalse(allDefault.includeClaims());

        var allClaims = AdvancementCommandRegistrar.parseResetTail("--include-claims");
        assertNull(allClaims.kind());
        assertTrue(allClaims.includeClaims());

        var specific = AdvancementCommandRegistrar.parseResetTail("adv aether:mining_1");
        assertEquals(TargetKind.ADV, specific.kind());
        assertEquals("aether:mining_1", specific.id());
        assertFalse(specific.includeClaims());

        var specificWithClaims = AdvancementCommandRegistrar.parseResetTail("chl wheat_bundle --include-claims");
        assertEquals(TargetKind.CHL, specificWithClaims.kind());
        assertEquals("wheat_bundle", specificWithClaims.id());
        assertTrue(specificWithClaims.includeClaims());

        var claimsFirst = AdvancementCommandRegistrar.parseResetTail("--include-claims qst angler");
        assertEquals(TargetKind.QST, claimsFirst.kind());
        assertEquals("angler", claimsFirst.id());
        assertTrue(claimsFirst.includeClaims());

        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseResetTail("adv"));
        assertThrows(IllegalArgumentException.class, () -> AdvancementCommandRegistrar.parseResetTail("bogus foo"));
    }
}
