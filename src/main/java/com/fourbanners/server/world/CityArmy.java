package com.fourbanners.server.world;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Stored in army.state and city_garrison.armies; also the public battlefield representation. */
public class CityArmy {
    public String id;
    public String ownerId;
    public String leaderId;
    public String name;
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
    public long food;
    public List<Slot> slots = new ArrayList<>();
    public String destinationCityId;
    public Integer targetX;
    public Integer targetY;
    public Instant departsAt;
    public Instant arrivesAt;

    public record Slot(int tier, long count) { }
}
