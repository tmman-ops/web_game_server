package com.fourbanners.server.economy;

/** Each level costs twice the previous increment; neutral and player soldier kills count equally. */
public final class Progression {
    public static final long LEADER_BASE=100, PLAYER_BASE=5000;
    private Progression() { }
    public static int level(long kills,long base) {
        int level=1;
        while(kills>=base) {
            kills-=base;level++;
            if(base>Long.MAX_VALUE/2)break;
            base*=2;
        }
        return level;
    }
    public static long nextKills(int level,long base) {
        long total=0;
        for(int i=0;i<level;i++) {
            if(Long.MAX_VALUE-total<base)return Long.MAX_VALUE;
            total+=base;
            if(base>Long.MAX_VALUE/2)return Long.MAX_VALUE;
            base*=2;
        }
        return total;
    }
    public static void credit(PlayerState.Leader leader,long kills) {
        leader.kills+=kills;
        int next=level(leader.kills,LEADER_BASE);
        if(next<=leader.level)return;
        leader.attack+=growth(leader.attackGrowth,leader.level,next);
        leader.speed+=growth(leader.speedGrowth,leader.level,next);
        leader.leadership+=growth(leader.leadershipGrowth,leader.level,next);
        leader.level=next;
    }
    private static int growth(double rate,int old,int next) {
        return (int)Math.floor(rate*(next-1))-(int)Math.floor(rate*(old-1));
    }
}
