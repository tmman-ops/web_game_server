package com.fourbanners.server.economy;

public enum BuildingType {
    LUMBERYARD("wood"),
    IRON_MINE("iron"),
    FARM("food"),
    MARKET("money"),
    WAREHOUSE(null),
    INFANTRY_BARRACKS(null),
    CAVALRY_BARRACKS(null),
    ARCHERY_RANGE(null);

    private final String resource;

    BuildingType(String resource) {
        this.resource = resource;
    }

    /** Produced resource ({@code wood|iron|food|money}) or null. */
    public String resource() {
        return resource;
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
