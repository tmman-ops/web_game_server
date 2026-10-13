package com.fourbanners.server.economy;

public enum BuildingType {
    LUMBERYARD("wood"),
    IRON_MINE("iron"),
    FARM("food"),
    MARKET("money"),
    WAREHOUSE(null),
    INFANTRY_BARRACKS(null, true),
    CAVALRY_BARRACKS(null, true),
    ARCHERY_RANGE(null, true),
    TECHNOLOGY(null);

    private final String resource;
    private final boolean military;

    BuildingType(String resource) {
        this(resource, false);
    }

    BuildingType(String resource, boolean military) {
        this.resource = resource;
        this.military = military;
    }

    /** Produced resource ({@code wood|iron|food|money}) or null. */
    public String resource() {
        return resource;
    }

    /** True for troop-training buildings (barracks), which level up faster and gate high tiers. */
    public boolean military() {
        return military;
    }

    public static BuildingType parse(String value) {
        if (value == null) {
            return null;
        }
        for (BuildingType t : values()) {
            if (t.name().equals(value)) {
                return t;
            }
        }
        return null;
    }
}
