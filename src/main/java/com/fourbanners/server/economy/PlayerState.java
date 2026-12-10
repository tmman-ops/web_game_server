package com.fourbanners.server.economy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A player's private economy aggregate, persisted as JSONB in {@code player_state.state}.
 * Mutable on purpose: it is loaded under a row lock, settled, mutated and written back
 * inside one transaction by {@link EconomyService}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PlayerState {

    public int schemaVersion = 1;
    public double money;
    public int level = 1;
    public long kills;
    /** All lands are settled together up to this instant. */
    public Instant settledAt;
    /** Last UTC day whose daily money has been granted. */
    public LocalDate lastDailyDate;
    public Instant recruitAvailableAt;
    public List<Land> lands = new ArrayList<>();
    public List<Leader> leaders = new ArrayList<>();
    /**
     * Pending timed jobs (costs already paid), in creation order. Absent in states written before
     * timed jobs existed, which then deserialize to an empty list. A job is removed exactly when it
     * completes, in the same transaction that applies its effect.
     */
    public List<Job> jobs = new ArrayList<>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Land {
        public String id;
        public String cityId;
        public double wood;
        public double iron;
        public double food;
        public Instant createdAt;
        public List<Building> buildings = new ArrayList<>();
        public List<SoldierStack> soldiers = new ArrayList<>();
        /** Invented soldier tiers as {@code TYPE:tier} strings; tier 1 is always known. */
        public List<String> invented = new ArrayList<>();

        public boolean hasInvented(String type, int tier) {
            return tier <= 1 || invented.contains(type + ":" + tier);
        }

        public void invent(String type, int tier) {
            String key = type + ":" + tier;
            if (!invented.contains(key)) {
                invented.add(key);
                invented.sort(Comparator.naturalOrder());
            }
        }

        public Building buildingAt(int slot) {
            for (Building b : buildings) {
                if (b.slot == slot) {
                    return b;
                }
            }
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Building {
        public int slot;
        public String type;
        public int level;

        public Building() {
        }

        public Building(int slot, String type, int level) {
            this.slot = slot;
            this.type = type;
            this.level = level;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SoldierStack {
        public String type;
        public int tier;
        public long count;

        public SoldierStack() {
        }

        public SoldierStack(String type, int tier, long count) {
            this.type = type;
            this.tier = tier;
            this.count = count;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Leader {
        public String id;
        public String name;
        public String nameZh;
        public String rarity;
        public int level = 1;
        public long kills;
        public int attack;
        public int speed;
        public int leadership;
        public double attackGrowth;
        public double speedGrowth;
        public double leadershipGrowth;
        public Instant recruitedAt;
        public String recruitedInCityId;
    }

    /** A timed BUILD, TRAIN, INVENT or TRANSFER whose cost was charged when it was queued. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Job {
        public static final String BUILD = "BUILD";
        public static final String TRAIN = "TRAIN";
        public static final String INVENT = "INVENT";
        public static final String TRANSFER = "TRANSFER";
        public static final String PENDING = "PENDING";
        public static final String WAITING_STORAGE = "WAITING_STORAGE";

        public String id;
        public String kind;
        public String landId;
        /** TRANSFER destination; null otherwise. */
        public String targetLandId;
        /** Building type (BUILD) or unit type (TRAIN/INVENT); null for TRANSFER. */
        public String type;
        public Integer slot;
        public Integer targetLevel;
        public Integer tier;
        public Integer count;
        /** Resources paid (BUILD/TRAIN) or carried (TRANSFER). */
        public long wood;
        public long iron;
        public long food;
        /** Money paid (BUILD/TRAIN cost, TRANSFER fee). */
        public long moneyCost;
        public Instant startedAt;
        public Instant finishesAt;
        public String status = PENDING;
    }
}
