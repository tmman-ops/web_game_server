package com.fourbanners.server.world;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Generates the reference world: 100 cities on a 1600x1000 canvas, four countries in the corners
 * with four multiplier-1 starting cities each, and 50/40/10 cities at multiplier 1/1.5/3.
 *
 * <p>Fairness: one quadrant is generated randomly and mirrored into the other three, so every
 * country sees the same geometry, ten 150% cities and two or three 300% cities. High-value cities
 * sit near the map centre, far from the starting corner. Routes are a Euclidean minimum
 * spanning tree (guaranteeing connectivity) plus short non-crossing extra links.
 */
public final class WorldGenerator {

    public static final int WIDTH = 1600;
    public static final int HEIGHT = 1000;

    public record Country(String id, String name, String nameZh, String color) {
    }

    public record City(String id, String name, String nameZh, int x, int y, String countryId,
                       double multiplier, boolean initial, int neutralSoldiers) {
    }

    public record Route(String from, String to) {
    }

    public record World(List<Country> countries, List<City> cities, List<Route> routes) {
    }

    /** Corner order: top-left, top-right, bottom-left, bottom-right. */
    public static final List<Country> COUNTRIES = List.of(
            new Country("azure", "Azure Dragon", "青龍國", "#2f7fd8"),
            new Country("vermilion", "Vermilion Bird", "朱雀國", "#d8432f"),
            new Country("white", "White Tiger", "白虎國", "#c9c9c9"),
            new Country("black", "Black Tortoise", "玄武國", "#3b3b46"));

    private static final String[][] PREFIXES = {
            {"Ash", "灰"}, {"Oak", "橡"}, {"Stone", "石"}, {"River", "河"}, {"Iron", "鐵"},
            {"Gold", "金"}, {"Silver", "銀"}, {"Red", "赤"}, {"White", "白"}, {"Black", "黑"},
            {"Green", "青"}, {"North", "北"}, {"South", "南"}, {"East", "東"}, {"West", "西"},
            {"High", "高"}, {"Long", "長"}, {"Wolf", "狼"}, {"Eagle", "鷹"}, {"Pine", "松"},
            {"Willow", "柳"}, {"Maple", "楓"}, {"Frost", "霜"}, {"Sun", "日"}, {"Moon", "月"}};
    private static final String[][] SUFFIXES = {
            {"ford", "渡"}, {"haven", "港"}, {"burg", "堡"}, {"field", "原"}, {"gate", "關"},
            {"hold", "寨"}, {"vale", "谷"}, {"ridge", "嶺"}, {"port", "津"}, {"wood", "林"},
            {"crest", "峰"}, {"bridge", "橋"}};

    private static final int PER_QUADRANT = 25;
    private static final int MIN_DIST = 52;
    private static final double EXTRA_ROUTE_MAX = 118;
    private static final int MAX_DEGREE = 5;

    private WorldGenerator() {
    }

    public static World generate(long seed) {
        Random rnd = new Random(seed);
        for (int attempt = 0; attempt < 50; attempt++) {
            World w = tryGenerate(rnd);
            if (w != null) {
                return w;
            }
        }
        throw new IllegalStateException("World generation failed for seed " + seed);
    }

    private record P(int x, int y, double mult, boolean initial) {
    }

    /** Mirrored regions, fixed counts and a minimum centre-to-centre spacing. */
    public static World configured(long seed,int circles,int triangles,int squares,int spacing) {
        int per=(circles+triangles+squares)/4;
        Random random=new Random(seed);
        List<int[]> positions=new ArrayList<>();
        for(int y=40;y<HEIGHT/2-spacing/2;y+=spacing)
            for(int x=40;x<WIDTH/2-spacing/2;x+=spacing)positions.add(new int[]{x,y});
        if(positions.size()<per)throw new IllegalArgumentException("City count does not fit the requested spacing.");
        Collections.shuffle(positions,random);
        positions=new ArrayList<>(positions.subList(0,per));
        positions.sort(Comparator.comparingDouble(p->Math.hypot(p[0],p[1])));
        List<Double> multipliers=new ArrayList<>();
        for(int i=8;i<circles/4;i++)multipliers.add(1.0);
        for(int i=0;i<triangles/4;i++)multipliers.add(1.5);
        for(int i=0;i<squares/4;i++)multipliers.add(3.0);
        Collections.shuffle(multipliers,random);
        List<City> cities=new ArrayList<>();
        for(int q=0;q<4;q++)for(int i=0;i<per;i++) {
            int n=cities.size();var point=positions.get(i);boolean initial=i<4;
            double mult=i<8?1:multipliers.get(i-8);
            String[] prefix=PREFIXES[n/SUFFIXES.length%PREFIXES.length],suffix=SUFFIXES[n%SUFFIXES.length];
            cities.add(new City(String.format("city-%03d",n+1),prefix[0]+suffix[0],prefix[1]+suffix[1],
                    q%2==0?point[0]:WIDTH-point[0],q<2?point[1]:HEIGHT-point[1],initial?COUNTRIES.get(q).id():null,mult,initial,initial?0:neutralSoldiers(mult)));
        }
        // Connect non-starting cities first, then attach each starting city only to circles.
        List<Route> roads=new ArrayList<>(routes(cities.stream().filter(c->!c.initial()).toList()));
        for(var city:cities)if(city.initial()) {
            cities.stream().filter(c->!c.initial()&&c.multiplier()==1&&region(c)==region(city))
                    .sorted(Comparator.comparingDouble(c->dist(city,c))).limit(2).forEach(c->{
                        roads.add(city.id().compareTo(c.id())<0?new Route(city.id(),c.id()):new Route(c.id(),city.id()));
                    });
        }
        return new World(COUNTRIES,List.copyOf(cities),List.copyOf(roads));
    }

    private static World tryGenerate(Random rnd) {
        List<int[]> pts = new ArrayList<>();
        // Starting cluster near the corner, high-value cluster near the map centre.
        if (!sample(rnd, pts, 4, 50, 230, 50, 200)) return null;
        if (!sample(rnd, pts, 3, 560, 770, 320, 475)) return null;
        if (!sample(rnd, pts, PER_QUADRANT - 7, 40, 775, 40, 475)) return null;

        List<P> quad = new ArrayList<>();
        for (int i = 0; i < 4; i++) quad.add(new P(pts.get(i)[0], pts.get(i)[1], 1.0, true));
        for (int i = 4; i < 7; i++) quad.add(new P(pts.get(i)[0], pts.get(i)[1], 3.0, false));
        List<int[]> others = new ArrayList<>(pts.subList(7, pts.size()));
        others.sort(Comparator.comparingDouble(p -> Math.hypot(p[0], p[1])));
        // Keep four nearby cities basic, then choose ten productive cities per quadrant.
        List<Integer> outer = new ArrayList<>();
        for (int i = 4; i < others.size(); i++) outer.add(i);
        Collections.shuffle(outer, rnd);
        Set<Integer> boosted = new HashSet<>(outer.subList(0, 10));
        for (int i = 0; i < others.size(); i++) {
            quad.add(new P(others.get(i)[0], others.get(i)[1], boosted.contains(i) ? 1.5 : 1.0, false));
        }

        List<String[]> names = new ArrayList<>();
        for (String[] p : PREFIXES) {
            for (String[] s : SUFFIXES) {
                names.add(new String[] {p[0] + s[0], p[1] + s[1]});
            }
        }
        Collections.shuffle(names, rnd);

        List<City> cities = new ArrayList<>();
        int n = 0;
        for (int q = 0; q < 4; q++) {
            boolean flipX = q == 1 || q == 3;
            boolean flipY = q == 2 || q == 3;
            for (P p : quad) {
                int x = flipX ? WIDTH - p.x() : p.x();
                int y = flipY ? HEIGHT - p.y() : p.y();
                String[] name = names.get(n);
                // Ten prime cities cannot divide evenly among four corners: opposite corners
                // get three and the other pair two, keeping the original 50/40/10 ratio.
                double mult = p == quad.get(6) && (q == 1 || q == 2) ? 1.0 : p.mult();
                int soldiers = p.initial() ? 0 : neutralSoldiers(mult);
                cities.add(new City(String.format("city-%03d", n + 1), name[0], name[1], x, y,
                        p.initial() ? COUNTRIES.get(q).id() : null, mult, p.initial(), soldiers));
                n++;
            }
        }

        List<Route> routes = routes(cities);
        if (!connected(cities, routes)) {
            return null;
        }
        return new World(COUNTRIES, cities, routes);
    }

    private static int neutralSoldiers(double mult) {
        return mult >= 3 ? 15000 : mult >= 1.5 ? 6000 : 2000;
    }

    /** Add 50 neutral settlements and alternate roads without moving cities or removing routes. */
    public static World expand(World original, long seed) {
        Random rnd = new Random(seed ^ 0x455850414e44L);
        List<City> cities = new ArrayList<>(original.cities());
        List<int[]> edges = new ArrayList<>();
        var indexes = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < cities.size(); i++) indexes.put(cities.get(i).id(), i);
        for (Route r : original.routes()) edges.add(new int[] {indexes.get(r.from()), indexes.get(r.to())});
        Set<String> names = new HashSet<>();
        for (City c : cities) names.add(c.name());
        int nextId = cities.stream().mapToInt(c -> Integer.parseInt(c.id().substring(5))).max().orElse(0) + 1;
        for (int i = 0; i < 50; i++) {
            // Round-robin quadrants, choosing open space away from both settlements and roads.
            int q = i % 4;
            City best = null;
            double clearance = -1;
            for (int attempt = 0; attempt < 1000; attempt++) {
                int x = 40 + rnd.nextInt(WIDTH / 2 - 80) + (q % 2) * WIDTH / 2;
                int y = 40 + rnd.nextInt(HEIGHT / 2 - 80) + (q / 2) * HEIGHT / 2;
                if (i >= 45) { x = 560 + rnd.nextInt(481); y = 320 + rnd.nextInt(361); }
                City candidate = new City("", "", "", x, y, null, 1, false, 0);
                if (i >= 45 && cities.stream().anyMatch(c -> c.initial() && dist(c, candidate) <= 350)) continue;
                double gap = cities.stream().mapToDouble(c -> dist(c, candidate)).min().orElse(1000);
                for (int[] e : edges) gap = Math.min(gap, pointSegmentDistance(candidate, cities.get(e[0]), cities.get(e[1])) * 2);
                if (gap > clearance) { best = candidate; clearance = gap; }
            }
            String[] name = null;
            for (String[] p : PREFIXES) {
                for (String[] s : SUFFIXES) {
                    if (names.add(p[0] + s[0])) { name = new String[] {p[0] + s[0], p[1] + s[1]}; break; }
                }
                if (name != null) break;
            }
            if (name == null) throw new IllegalStateException("No unused city names");
            // 25 basic, 20 productive, five prime settlements across all four quadrants.
            double mult = i < 25 ? 1 : i < 45 ? 1.5 : 3;
            int n = cities.size();
            cities.add(new City(String.format("city-%03d", nextId++), name[0], name[1], best.x(), best.y(),
                    null, mult, false, neutralSoldiers(mult)));
            List<Integer> neighbours = new ArrayList<>();
            for (int j = 0; j < n; j++) neighbours.add(j);
            neighbours.sort(Comparator.comparingDouble(j -> dist(cities.get(n), cities.get(j))));
            boolean linked = false;
            for (int j : neighbours) {
                int[] edge = {j, n};
                if (crossesAny(cities, edge, edges) || passesNearCity(cities, edge)) continue;
                edges.add(edge); linked = true; break;
            }
            if (!linked) throw new IllegalStateException("Could not connect new city");
        }
        Set<Long> present = new HashSet<>();
        int[] degree = new int[cities.size()];
        for (int[] e : edges) { present.add(key(e[0], e[1])); degree[e[0]]++; degree[e[1]]++; }
        List<int[]> candidates = new ArrayList<>();
        for (int i = 0; i < cities.size(); i++) for (int j = i + 1; j < cities.size(); j++) {
            if (dist(cities.get(i), cities.get(j)) <= 200) candidates.add(new int[] {i, j});
        }
        candidates.sort(Comparator.comparingDouble(e -> dist(cities.get(e[0]), cities.get(e[1]))));
        for (int[] e : candidates) {
            if (present.contains(key(e[0], e[1])) || degree[e[0]] >= MAX_DEGREE || degree[e[1]] >= MAX_DEGREE
                    || crossesAny(cities, e, edges) || passesNearCity(cities, e)) continue;
            edges.add(e); present.add(key(e[0], e[1])); degree[e[0]]++; degree[e[1]]++;
        }
        List<Route> routes = edges.stream().map(e -> {
            String a = cities.get(e[0]).id(), b = cities.get(e[1]).id();
            return a.compareTo(b) < 0 ? new Route(a, b) : new Route(b, a);
        }).sorted(Comparator.comparing(Route::from).thenComparing(Route::to)).toList();
        return new World(original.countries(), List.copyOf(cities), routes);
    }

    /** Protect starting clusters; two guarded corridors per neighbouring region, randomized tiers elsewhere. */
    public static World rebalance(World original, long seed) {
        return rebalance(original, seed, false);
    }

    public static World rebalance(World original, long seed, boolean preserveRoads) {
        var byId = new java.util.HashMap<String, City>();
        original.cities().forEach(c -> byId.put(c.id(), c));
        Set<String> protectedCities = new HashSet<>();
        original.cities().stream().filter(City::initial).forEach(c -> protectedCities.add(c.id()));
        for (Route r : original.routes()) {
            if (byId.get(r.from()).initial()) protectedCities.add(r.to());
            if (byId.get(r.to()).initial()) protectedCities.add(r.from());
        }
        Random rnd = new Random(seed ^ 0x464f525453L);
        List<Route> shuffled = new ArrayList<>(original.routes());
        Collections.shuffle(shuffled, rnd);
        List<Route> roads = new ArrayList<>();
        Set<String> triangles = new HashSet<>();
        var corridors = new java.util.HashMap<Integer,Integer>();
        for (Route r : shuffled) {
            int a = region(byId.get(r.from())), b = region(byId.get(r.to()));
            if (a == b) { roads.add(r); continue; }
            int pair = Math.min(a,b)*4 + Math.max(a,b);
            if (!preserveRoads && (protectedCities.contains(r.from()) || protectedCities.contains(r.to()) || corridors.getOrDefault(pair,0)>=2)) continue;
            roads.add(r); triangles.add(r.from()); triangles.add(r.to());
            corridors.merge(pair,1,Integer::sum);
        }
        if (!connected(original.cities(), roads)) throw new IllegalStateException("Guarded map would disconnect a starting region");
        List<City> candidates = new ArrayList<>(original.cities());
        Collections.shuffle(candidates,rnd);
        Set<String> squares = new HashSet<>();
        int[] squareCounts = new int[4];
        int[] triangleCounts = new int[4];
        for (String id : triangles) triangleCounts[region(byId.get(id))]++;
        for (City c : candidates) {
            if (squareCounts[region(c)]==4) continue;
            if (protectedCities.contains(c.id()) || triangles.contains(c.id())) continue;
            if (original.cities().stream().anyMatch(s -> s.initial() && dist(c,s)<=350)) continue;
            squares.add(c.id());
            squareCounts[region(c)]++;
        }
        for (City c : candidates) {
            if (triangleCounts[region(c)]>=8) continue;
            if (!protectedCities.contains(c.id()) && !squares.contains(c.id()) && triangles.add(c.id())) triangleCounts[region(c)]++;
        }
        if (java.util.Arrays.stream(squareCounts).anyMatch(n -> n!=4)
                || java.util.Arrays.stream(triangleCounts).anyMatch(n -> n!=8)
                || triangles.stream().anyMatch(protectedCities::contains)) throw new IllegalStateException("Not enough safe cities for equal regional tiers");
        List<City> cities = original.cities().stream().map(c -> {
            double mult = squares.contains(c.id()) ? 3 : triangles.contains(c.id()) ? 1.5 : 1;
            return new City(c.id(),c.name(),c.nameZh(),c.x(),c.y(),c.countryId(),mult,c.initial(),
                    c.countryId()==null ? neutralSoldiers(mult) : c.neutralSoldiers());
        }).toList();
        roads.sort(Comparator.comparing(Route::from).thenComparing(Route::to));
        return new World(original.countries(),cities,List.copyOf(roads));
    }

    private static int region(City c) { return (c.x()>=WIDTH/2?1:0)+(c.y()>=HEIGHT/2?2:0); }

    private static boolean sample(Random rnd, List<int[]> pts, int count, int x0, int x1, int y0, int y1) {
        int placed = 0;
        for (int tries = 0; placed < count && tries < 200_000; tries++) {
            int x = x0 + rnd.nextInt(x1 - x0 + 1);
            int y = y0 + rnd.nextInt(y1 - y0 + 1);
            boolean ok = true;
            for (int[] p : pts) {
                if (Math.hypot(p[0] - x, p[1] - y) < MIN_DIST) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                pts.add(new int[] {x, y});
                placed++;
            }
        }
        return placed == count;
    }

    private static List<Route> routes(List<City> cities) {
        int n = cities.size();
        List<int[]> edges = new ArrayList<>();
        int[] degree = new int[n];
        // Prim's MST: connected and planar.
        boolean[] in = new boolean[n];
        double[] best = new double[n];
        int[] parent = new int[n];
        java.util.Arrays.fill(best, Double.MAX_VALUE);
        best[0] = 0;
        parent[0] = -1;
        for (int k = 0; k < n; k++) {
            int u = -1;
            for (int i = 0; i < n; i++) {
                if (!in[i] && (u < 0 || best[i] < best[u])) u = i;
            }
            in[u] = true;
            if (parent[u] >= 0) {
                edges.add(new int[] {parent[u], u});
                degree[u]++;
                degree[parent[u]]++;
            }
            for (int v = 0; v < n; v++) {
                double d = dist(cities.get(u), cities.get(v));
                if (!in[v] && d < best[v]) {
                    best[v] = d;
                    parent[v] = u;
                }
            }
        }
        Set<Long> present = new HashSet<>();
        for (int[] e : edges) present.add(key(e[0], e[1]));

        List<int[]> candidates = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (dist(cities.get(i), cities.get(j)) <= EXTRA_ROUTE_MAX) candidates.add(new int[] {i, j});
            }
        }
        candidates.sort(Comparator.comparingDouble(e -> dist(cities.get(e[0]), cities.get(e[1]))));
        for (int[] c : candidates) {
            if (present.contains(key(c[0], c[1])) || degree[c[0]] >= MAX_DEGREE || degree[c[1]] >= MAX_DEGREE) continue;
            if (crossesAny(cities, c, edges) || passesNearCity(cities, c)) continue;
            edges.add(c);
            present.add(key(c[0], c[1]));
            degree[c[0]]++;
            degree[c[1]]++;
        }

        List<Route> routes = new ArrayList<>();
        for (int[] e : edges) {
            String a = cities.get(e[0]).id();
            String b = cities.get(e[1]).id();
            routes.add(a.compareTo(b) < 0 ? new Route(a, b) : new Route(b, a));
        }
        routes.sort(Comparator.comparing(Route::from).thenComparing(Route::to));
        return routes;
    }

    private static long key(int a, int b) {
        return a < b ? ((long) a << 32) | b : ((long) b << 32) | a;
    }

    private static double dist(City a, City b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }

    private static boolean crossesAny(List<City> cities, int[] c, List<int[]> edges) {
        City a = cities.get(c[0]);
        City b = cities.get(c[1]);
        for (int[] e : edges) {
            if (e[0] == c[0] || e[0] == c[1] || e[1] == c[0] || e[1] == c[1]) continue;
            if (segmentsCross(a, b, cities.get(e[0]), cities.get(e[1]))) return true;
        }
        return false;
    }

    private static boolean passesNearCity(List<City> cities, int[] c) {
        City a = cities.get(c[0]);
        City b = cities.get(c[1]);
        for (int i = 0; i < cities.size(); i++) {
            if (i == c[0] || i == c[1]) continue;
            if (pointSegmentDistance(cities.get(i), a, b) < 20) return true;
        }
        return false;
    }

    private static double pointSegmentDistance(City p, City a, City b) {
        double dx = b.x() - a.x();
        double dy = b.y() - a.y();
        double t = ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / (dx * dx + dy * dy);
        t = Math.max(0, Math.min(1, t));
        return Math.hypot(a.x() + t * dx - p.x(), a.y() + t * dy - p.y());
    }

    private static boolean segmentsCross(City p1, City p2, City p3, City p4) {
        long d1 = orient(p3, p4, p1);
        long d2 = orient(p3, p4, p2);
        long d3 = orient(p1, p2, p3);
        long d4 = orient(p1, p2, p4);
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
    }

    private static long orient(City a, City b, City c) {
        return (long) (b.x() - a.x()) * (c.y() - a.y()) - (long) (b.y() - a.y()) * (c.x() - a.x());
    }

    public static boolean connected(List<City> cities, List<Route> routes) {
        if (cities.isEmpty()) return true;
        java.util.Map<String, List<String>> adj = new java.util.HashMap<>();
        for (City c : cities) adj.put(c.id(), new ArrayList<>());
        for (Route r : routes) {
            adj.get(r.from()).add(r.to());
            adj.get(r.to()).add(r.from());
        }
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(cities.get(0).id());
        seen.add(cities.get(0).id());
        while (!queue.isEmpty()) {
            for (String next : adj.get(queue.poll())) {
                if (seen.add(next)) queue.add(next);
            }
        }
        return seen.size() == cities.size();
    }
}
