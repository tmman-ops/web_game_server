package com.fourbanners.server.economy;

import java.util.List;

/** Historical people, not Romance-only characters. See docs/historical-leaders.md. */
public final class HistoricalLeaderNames {
    public record Name(String english, String chinese) { }

    public static final List<Name> NAMES = """
            Cao Cao|曹操
            Cao Pi|曹丕
            Cao Ren|曹仁
            Cao Hong|曹洪
            Cao Chun|曹純
            Cao Xiu|曹休
            Cao Zhen|曹真
            Cao Zhang|曹彰
            Xiahou Dun|夏侯惇
            Xiahou Yuan|夏侯淵
            Xiahou Shang|夏侯尚
            Xiahou Ba|夏侯霸
            Zhang Liao|張遼
            Zhang He|張郃
            Xu Huang|徐晃
            Yu Jin|于禁
            Yue Jin|樂進
            Li Dian|李典
            Dian Wei|典韋
            Xu Chu|許褚
            Pang De|龐德
            Zang Ba|臧霸
            Wen Ping|文聘
            Li Tong|李通
            Man Chong|滿寵
            Guo Huai|郭淮
            Hao Zhao|郝昭
            Chen Tai|陳泰
            Deng Ai|鄧艾
            Zhong Hui|鍾會
            Sima Yi|司馬懿
            Sima Shi|司馬師
            Sima Zhao|司馬昭
            Xun Yu|荀彧
            Xun You|荀攸
            Guo Jia|郭嘉
            Jia Xu|賈詡
            Cheng Yu|程昱
            Liu Ye|劉曄
            Jia Kui|賈逵
            Chen Qun|陳群
            Chen Jiao|陳矯
            Wang Lang|王朗
            Zhong Yao|鍾繇
            Zhuge Dan|諸葛誕
            Guanqiu Jian|毌丘儉
            Wang Ling|王凌
            Wang Chang|王昶
            Wen Qin|文欽
            Wen Yang|文鴦
            Liu Bei|劉備
            Guan Yu|關羽
            Zhang Fei|張飛
            Zhao Yun|趙雲
            Ma Chao|馬超
            Huang Zhong|黃忠
            Zhuge Liang|諸葛亮
            Pang Tong|龐統
            Fa Zheng|法正
            Xu Shu|徐庶
            Wei Yan|魏延
            Jiang Wei|姜維
            Wang Ping|王平
            Ma Dai|馬岱
            Chen Dao|陳到
            Guan Ping|關平
            Guan Xing|關興
            Zhang Bao|張苞
            Zhang Yi (Bogong)|張翼
            Zhang Yi (Junsi)|張裔
            Zhang Ni|張嶷
            Liao Hua|廖化
            Zong Yu|宗預
            Deng Zhi|鄧芝
            Wu Yi|吳壹
            Wu Ban|吳班
            Li Yan|李嚴
            Huang Quan|黃權
            Huo Jun|霍峻
            Huo Yi|霍弋
            Luo Xian|羅憲
            Jiang Wan|蔣琬
            Fei Yi|費禕
            Dong Yun|董允
            Ma Liang|馬良
            Ma Su|馬謖
            Jian Yong|簡雍
            Mi Zhu|糜竺
            Sun Qian|孫乾
            Yi Ji|伊籍
            Sun Jian|孫堅
            Sun Ce|孫策
            Sun Quan|孫權
            Zhou Yu|周瑜
            Lu Su|魯肅
            Lü Meng|呂蒙
            Lu Xun|陸遜
            Lu Kang|陸抗
            Cheng Pu|程普
            Huang Gai|黃蓋
            Han Dang|韓當
            Zu Mao|祖茂
            Taishi Ci|太史慈
            Gan Ning|甘寧
            Ling Tong|凌統
            Ling Cao|凌操
            Zhou Tai|周泰
            Jiang Qin|蔣欽
            Dong Xi|董襲
            Xu Sheng|徐盛
            Ding Feng|丁奉
            Chen Wu|陳武
            Pan Zhang|潘璋
            Zhu Ran|朱然
            Zhu Huan|朱桓
            Zhu Zhi|朱治
            Zhu Ju|朱據
            Lü Fan|呂範
            Lü Dai|呂岱
            Quan Cong|全琮
            He Qi|賀齊
            Zhuge Jin|諸葛瑾
            Zhuge Ke|諸葛恪
            Zhang Zhao|張昭
            Zhang Hong|張紘
            Gu Yong|顧雍
            Bu Zhi|步騭
            Kan Ze|闞澤
            Sun Shao (Gongli)|孫韶
            Sun Huan (Shuwu)|孫桓
            Lü Bu|呂布
            Gao Shun|高順
            Chen Gong|陳宮
            Yuan Shao|袁紹
            Yuan Shu|袁術
            Yan Liang|顏良
            Wen Chou|文醜
            Tian Feng|田豐
            Ju Shou|沮授
            Shen Pei|審配
            Qu Yi|麴義
            Gongsun Zan|公孫瓚
            Dong Zhuo|董卓
            Hua Xiong|華雄
            Ma Teng|馬騰
            Han Sui|韓遂
            Zhang Xiu|張繡
            Huangfu Song|皇甫嵩
            Zhu Jun|朱儁
            Lu Zhi|盧植
            """.lines().map(line -> line.split("\\|"))
            .map(parts -> new Name(parts[0], parts[1])).toList();

    public static boolean applies(String rarity) {
        return "A".equals(rarity) || "B".equals(rarity);
    }

    private HistoricalLeaderNames() { }
}
