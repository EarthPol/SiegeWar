package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.control.Protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The native upfront fee is part of the reservation, but only the warchest is awarded. */
public record NativeSiegeTerms(long upfrontMinor, long warChestMinor, Base base) {
    public enum Base { CONQUEST, REVOLT }
    public static final String LEGACY_PROVIDER = "siegewar:native-conquest";
    public static final String PROVIDER = "siegewar:native-siege";
    private static final String UPFRONT = "siegebridge:native/upfront-minor";
    private static final String BASE = "siegebridge:native/base";

    public NativeSiegeTerms(long upfrontMinor, long warChestMinor) {
        this(upfrontMinor, warChestMinor, Base.CONQUEST);
    }

    public NativeSiegeTerms {
        // Previously persisted native conquest terms did not have a base field.
        if (base == null) base = Base.CONQUEST;
        if (upfrontMinor < 0 || warChestMinor < 0 || base == Base.REVOLT && warChestMinor != 0)
            throw new IllegalArgumentException("Invalid native siege cost");
        Math.addExact(upfrontMinor, warChestMinor);
    }

    public Map<String, String> freeze(Map<String, String> metadata) {
        var frozen = new LinkedHashMap<>(metadata);
        frozen.put(UPFRONT, Long.toString(upfrontMinor));
        frozen.put(BASE, base.name());
        return Map.copyOf(frozen);
    }

    public static boolean appliesTo(Protocol.Definition definition) {
        return PROVIDER.equals(definition.politicalProviderId()) || LEGACY_PROVIDER.equals(definition.politicalProviderId());
    }

    public static Base base(Protocol.Definition definition) {
        if (LEGACY_PROVIDER.equals(definition.politicalProviderId())) return Base.CONQUEST;
        String base = definition.customData().get(BASE);
        if (base == null) throw new IllegalArgumentException("Native siege is missing its frozen base type");
        return Base.valueOf(base);
    }

    public static UUID payer(Protocol.Definition definition) {
        return appliesTo(definition) && base(definition) == Base.REVOLT ? definition.townId() : definition.attackingNationId();
    }

    public static long reservationMinor(Protocol.Definition definition) {
        if (!appliesTo(definition)) return definition.warChestMinor();
        String upfront = definition.customData().get(UPFRONT);
        if (upfront == null) throw new IllegalArgumentException("Native siege is missing its frozen upfront fee");
        var terms = new NativeSiegeTerms(Long.parseLong(upfront), definition.warChestMinor(), base(definition));
        return terms.upfrontMinor() + terms.warChestMinor();
    }
}
