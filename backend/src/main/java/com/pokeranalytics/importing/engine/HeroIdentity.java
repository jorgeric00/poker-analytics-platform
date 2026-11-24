package com.pokeranalytics.importing.engine;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Decides whether a nickname is Hero on a given room (docs/09-data-model.md, players). A hand
 * history always says who it was dealt to, and a tournament summary always names its player — but
 * that is whoever's account exported the file, not necessarily the app's user (e.g. a friend's
 * files). With nicknames configured for a room ({@link HeroProperties}), only those are Hero:
 * hands dealt to anyone else are stored with that player as an ordinary opponent, and summaries
 * of anyone else are skipped. A room with no configured nicknames keeps the legacy rule: the
 * dealt-to player / summary player is Hero. Matching is case-insensitive (room nicknames are).
 */
@Component
@EnableConfigurationProperties(HeroProperties.class)
public class HeroIdentity {

    private final HeroProperties properties;

    public HeroIdentity(HeroProperties properties) {
        this.properties = properties;
    }

    /** @param room {@code ParsedHand.siteName} (any case), e.g. "Winamax" */
    public boolean isHero(String room, String nickname) {
        if (nickname == null) {
            return false;
        }
        List<String> configured = configuredFor(room);
        return configured.isEmpty() || configured.stream().anyMatch(n -> n.equalsIgnoreCase(nickname.trim()));
    }

    public List<String> configuredFor(String room) {
        if (room == null) {
            return List.of();
        }
        List<String> configured = properties.nicknames().get(room.toLowerCase(Locale.ROOT));
        return configured == null ? List.of() : configured.stream().filter(n -> !n.isBlank()).toList();
    }
}
