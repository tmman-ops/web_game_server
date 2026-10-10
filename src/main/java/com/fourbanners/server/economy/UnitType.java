package com.fourbanners.server.economy;

/** Troop types with the specification's confirmed battlefield movement and range. */
public enum UnitType {
    INFANTRY(BuildingType.INFANTRY_BARRACKS, 3, 1),
    CAVALRY(BuildingType.CAVALRY_BARRACKS, 6, 1),
    ARCHER(BuildingType.ARCHERY_RANGE, 3, 2);

    private final BuildingType building;
    private final int movement;
    private final int range;

    UnitType(BuildingType building, int movement, int range) {
        this.building = building;
        this.movement = movement;
        this.range = range;
    }

    public BuildingType building() {
        return building;
    }

    public int movement() {
        return movement;
    }

    public int range() {
        return range;
    }

    public static UnitType parse(String value) {
        if (value == null) {
            return null;
        }
        for (UnitType t : values()) {
            if (t.name().equals(value)) {
                return t;
            }
        }
        return null;
    }
}
