package com.fourbanners.server.economy;

import java.util.List;
import java.util.random.RandomGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.BalanceService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Fixed recruit templates; publishing never rewrites an already recruited leader. */
@Service
public class HeroCatalog {
    public record Hero(int id,String name,String nameZh,String rarity,int attack,int speed,int leadership,
                       double attackGrowth,double speedGrowth,double leadershipGrowth,boolean enabled) { }
    public record Entry(long revision,Hero hero) { }
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public HeroCatalog(JdbcTemplate jdbc,ObjectMapper mapper,BalanceService balances) {
        this.jdbc=jdbc;this.mapper=mapper;
        for(int i=0;i<HistoricalLeaderNames.NAMES.size();i++) {
            var name=HistoricalLeaderNames.NAMES.get(i);
            // A small S pool retains the configured rarity odds; template stats stay fixed.
            String rarity=List.of("曹操","劉備","孫權","諸葛亮","司馬懿","關羽","張飛","趙雲","呂布","周瑜","陸遜","張遼","郭嘉","荀彧","姜維").contains(name.chinese())?"S":i%3==0?"A":"B";
            var profile=balances.current().leaderProfiles().get(rarity);
            var random=new java.util.Random(7919L*(i+1));
            int range=profile.statMax()-profile.statMin()+1;
            var hero=new Hero(i+1,name.english(),name.chinese(),rarity,
                    profile.statMin()+random.nextInt(range),profile.statMin()+random.nextInt(range),profile.statMin()+random.nextInt(range),
                    growth(random,profile.growthMin(),profile.growthMax()),growth(random,profile.growthMin(),profile.growthMax()),growth(random,profile.growthMin(),profile.growthMax()),true);
            jdbc.update("INSERT INTO hero_catalog(id,definition) VALUES (?,?::jsonb) ON CONFLICT(id) DO NOTHING",hero.id(),json(hero));
        }
    }
    public List<Entry> all() {
        return jdbc.query("SELECT revision,definition::text FROM hero_catalog ORDER BY id",(r,i)->new Entry(r.getLong(1),read(r.getString(2))));
    }
    public void apply(PlayerState.Leader leader,RandomGenerator random) {
        if(!List.of("S","A","B").contains(leader.rarity))return;
        var choices=all().stream().map(Entry::hero).filter(h->h.enabled()&&h.rarity().equals(leader.rarity)).toList();
        if(choices.isEmpty())throw ApiException.conflict("NO_HERO_AVAILABLE","No enabled hero exists for this tier.");
        var h=choices.get(random.nextInt(choices.size()));
        leader.name=h.name();leader.nameZh=h.nameZh();leader.attack=h.attack();leader.speed=h.speed();leader.leadership=h.leadership();
        leader.attackGrowth=h.attackGrowth();leader.speedGrowth=h.speedGrowth();leader.leadershipGrowth=h.leadershipGrowth();
    }
    @Transactional
    public Entry update(long actor,Entry entry) {
        var h=entry.hero();
        if(h==null||h.name()==null||h.name().isBlank()||h.name().length()>64||h.nameZh()==null||h.nameZh().isBlank()||h.nameZh().length()>64||!List.of("S","A","B").contains(h.rarity())
                ||h.attack()<1||h.attack()>1000||h.speed()<1||h.speed()>1000||h.leadership()<1||h.leadership()>1000
                ||!validGrowth(h.attackGrowth())||!validGrowth(h.speedGrowth())||!validGrowth(h.leadershipGrowth()))
            throw ApiException.badRequest("INVALID_HERO","Check names, tier, abilities (1–1000) and growth (0–100).");
        jdbc.queryForList("SELECT id FROM hero_catalog ORDER BY id FOR UPDATE");
        var before=all().stream().filter(e->e.hero().id()==h.id()).findFirst().orElseThrow(()->ApiException.notFound("HERO_NOT_FOUND","Hero not found."));
        if(before.revision()!=entry.revision())throw ApiException.conflict("STALE_REVISION","Reload before editing this hero.");
        for(String tier:List.of("S","A","B"))if(all().stream().map(Entry::hero).map(old->old.id()==h.id()?h:old).noneMatch(v->v.enabled()&&v.rarity().equals(tier)))
            throw ApiException.conflict("EMPTY_HERO_TIER","Keep at least one enabled hero in each tier.");
        jdbc.update("UPDATE hero_catalog SET definition=?::jsonb,revision=revision+1 WHERE id=?",json(h),h.id());
        jdbc.update("INSERT INTO admin_edit_audit(actor,subject,before_value,after_value) VALUES (?,?,?::jsonb,?::jsonb)",actor,"hero:"+h.id(),json(before.hero()),json(h));
        return new Entry(entry.revision()+1,h);
    }
    private boolean validGrowth(double n){return Double.isFinite(n)&&n>=0&&n<=100;}
    private static double growth(java.util.Random random,double min,double max){return Math.round((min+random.nextDouble()*(max-min))*10)/10.0;}
    private Hero read(String json){try{return mapper.readValue(json,Hero.class);}catch(Exception e){throw new IllegalStateException(e);}}
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
}
