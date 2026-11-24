package com.pokeranalytics.importing.engine;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Which site nicknames are Hero, per room ({@code app.hero.nicknames.<room>} in application.yml,
 * room = {@code ParsedHand.siteName} lower-cased, e.g. {@code winamax}). See {@link HeroIdentity}.
 *
 * @param nicknames room → Hero's nicknames on that room; a room with no entry keeps the legacy rule
 *                  (whoever the hand history deals to is Hero)
 */
@ConfigurationProperties(prefix = "app.hero")
public record HeroProperties(Map<String, List<String>> nicknames) {

    public HeroProperties {
        nicknames = nicknames == null ? Map.of() : nicknames;
    }
}
