package com.fourbanners.server.ai;

/** Persisted identity, independent of display names and random decision timing. */
public enum AiPersonality {
    BALANCED("均衡派", "build army and strengthen economy", "INFANTRY", 50, 1, 1, ""),
    VANGUARD("步兵派", "build army to attack a city", "INFANTRY", 100, 1.1, .9, ""),
    GUARDIAN("守城派", "defend home territory", "INFANTRY", 80, .8, 1.2, "FARM"),
    BUILDER("建設派", "strengthen economy", "INFANTRY", 40, .6, 1.15, "LUMBERYARD"),
    MERCHANT("經商派", "strengthen economy", "ARCHER", 50, .65, 1.2, "MARKET"),
    EXPANDER("拓荒派", "expand territory and build army", "CAVALRY", 60, .85, 1.05, ""),
    LOYALIST("協作派", "build army for alliance support", "INFANTRY", 80, 1.4, 1, ""),
    TACTICIAN("戰術派", "build army with troop counters", "ARCHER", 70, 1.05, 1.1, "IRON_MINE"),
    RIDER("騎兵派", "build army to attack a city", "CAVALRY", 80, .9, 1, ""),
    ARCHER("弓兵派", "defend territory with army", "ARCHER", 70, .9, 1.1, "");

    public final String label, purpose, preferredUnit, economyBuilding;
    public final int trainingBatch;
    public final double cooperation, caution;
    public boolean militarySpecialist() {
        return this == VANGUARD || this == RIDER || this == ARCHER;
    }
    AiPersonality(String label,String purpose,String unit,int batch,double cooperation,double caution,String building) {
        this.label=label;this.purpose=purpose;this.preferredUnit=unit;this.trainingBatch=batch;
        this.cooperation=cooperation;this.caution=caution;this.economyBuilding=building;
    }
}
