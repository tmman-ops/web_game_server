package com.fourbanners.server.world;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Stored in army.state and city_garrison.armies; also the public battlefield representation. */
public class CityArmy {
    public String id;
    public String ownerId;
    public String ownerName;
    public String leaderId;
    public String name;
    public String nameZh;
    public String leaderRarity;
    public String countryId;
    public String color;
    public String cityId;
    public String type;
    public String classification;
    public int x;
    public int y;
    public int attack;
    public int speed;
    public int leadership;
    public double food;
    public String side;
    public boolean foodDepleted;
    public boolean strengthHidden;
    public List<Slot> slots = new ArrayList<>();
    public String destinationCityId;
    public Integer targetX;
    public Integer targetY;
    public Instant departsAt;
    public Instant arrivesAt;
    public Instant stationedAt;
    /** Remaining cities on a player-planned march; destinationCityId/arrivesAt remain the final destination/ETA. */
    public List<String> marchRoute = new ArrayList<>();
    public Instant nextHopAt;
    public int marchSecondsPerHop;

    public record Slot(int tier, long count) { }

    public static List<Slot> distribute(int tier, long total) {
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long count = total / 5 + (i < total % 5 ? 1 : 0);
            if (count > 0) slots.add(new Slot(tier, count));
        }
        return slots;
    }
}
