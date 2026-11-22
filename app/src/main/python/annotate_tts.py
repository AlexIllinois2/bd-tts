#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""听书专用内联注音：[[字词|pin1 yin2 ...]]
   规则来源: prompt.md
   v4：v3 基础上叠加 mozillazg/phrase-pinyin-data 大词表(41.3万条)系统性覆盖，
      小说专属词典后加载保证优先级。
"""
import os
import re
import sys
import logging
import jieba
import jieba.posseg as pseg
import decide_pinyin
from pypinyin import pinyin, Style, load_phrases_dict, load_single_dict

jieba.setLogLevel(logging.ERROR)

HAN = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]+")
SYL = re.compile(r"^[a-z]+[1-5]$")
MAX_WORD = 24
LARGE_DICT = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                          "large_pinyin_digits.tsv")

# ---- 0. 轻声词表（外部规则库甄别吸收）----
# 来源 MeloTTS melo/text/tone_sandhi.py::must_neural_tone_words（约 500 词），
# 与普通话"必读轻声词"交叉甄别，只保留语义单一、小说朗读适用者，末字标 5。
# 排除：①义项随轻声改变(东西/地方/多少/过去/大意/大方/下水/上头/对头/实在/买卖/
# 精神)；②MeloTTS 误标末字本调才规范(道士/提防/鸳鸯/丈夫/计划/蜡烛/石榴/胡同/
# 码头/上司/费用/困难/幸福/报复/资格)；③前几轮已单独处理(先生/明白/念叨/小子/
# 心思/思量)。全书增量预览 63 词均由本调或三声变调残值收敛到轻声，无反向改动。
_NEUTRAL = {
    # 称谓/人物
    "师父": "shi1 fu5", "师傅": "shi1 fu5", "少爷": "shao4 ye5",
    "姑娘": "gu1 niang5", "媳妇": "xi2 fu5", "女婿": "nv3 xu5",
    "外甥": "wai4 sheng5", "亲戚": "qin1 qi5", "老婆": "lao3 po5",
    "老头": "lao3 tou5", "东家": "dong1 jia5", "和尚": "he2 shang5",
    "朋友": "peng2 you5", "兄弟": "xiong1 di5", "孩子": "hai2 zi5",
    # 身体部位
    "胳膊": "ge1 bo5", "脑袋": "nao3 dai5", "指头": "zhi3 tou5",
    "指甲": "zhi3 jia5", "嘴巴": "zui3 ba5", "眼睛": "yan3 jing5",
    "耳朵": "er3 duo5", "脊梁": "ji3 liang5", "喉咙": "hou2 long5",
    # 日常物品
    "枕头": "zhen3 tou5", "桌子": "zhuo1 zi5", "椅子": "yi3 zi5",
    "房子": "fang2 zi5", "院子": "yuan4 zi5", "盘子": "pan2 zi5",
    "碟子": "die2 zi5", "筷子": "kuai4 zi5", "盒子": "he2 zi5",
    "袋子": "dai4 zi5", "铃铛": "ling2 dang5", "灯笼": "deng1 long5",
    "玻璃": "bo1 li5", "葫芦": "hu2 lu5", "豆腐": "dou4 fu5",
    "馄饨": "hun2 tun5", "算盘": "suan4 pan5", "砚台": "yan4 tai5",
    "扫帚": "sao4 zhou5", "簸箕": "bo4 ji5",
    # 常用动词
    "打算": "da3 suan5", "打听": "da3 ting5", "打量": "da3 liang5",
    "打发": "da3 fa5", "打点": "da3 dian5", "收拾": "shou1 shi5",
    "认识": "ren4 shi5", "告诉": "gao4 su5", "商量": "shang1 liang5",
    "打扮": "da3 ban5", "耽误": "dan1 wu5", "折腾": "zhe1 teng5",
    "巴结": "ba1 jie5", "琢磨": "zhuo2 mo5", "拨弄": "bo1 nong5",
    "拾掇": "shi2 duo5",
    # 形容/名词
    "规矩": "gui1 ju5", "漂亮": "piao4 liang5", "清楚": "qing1 chu5",
    "模糊": "mo2 hu5", "糊涂": "hu2 tu5", "舒服": "shu1 fu5",
    "热闹": "re4 nao5", "喜欢": "xi3 huan5", "消息": "xiao1 xi5",
    "时候": "shi2 hou5", "见识": "jian4 shi5", "委屈": "wei3 qu5",
    "能耐": "neng2 nai5", "岁数": "sui4 shu5", "称呼": "cheng1 hu5",
    "咳嗽": "ke2 sou5", "结实": "jie1 shi5", "扎实": "zha1 shi5",
    "妥当": "tuo3 dang5", "稳当": "wen3 dang5", "利落": "li4 luo5",
    "爽快": "shuang3 kuai5", "凉快": "liang2 kuai5", "勤快": "qin2 kuai5",
    "出息": "chu1 xi5", "别扭": "bie4 niu5", "门道": "men2 dao5",
    "闺女": "gui1 nv5", "应酬": "ying4 chou5", "盘算": "pan2 suan5",
    "收成": "shou1 cheng5",
    # ---- v27 补漏：MeloTTS 轻声词表 186 候选逐词甄别后新增（称谓/物品/动词/形容名词）----
    # 甄别剔除：造化(天地造化/造化之功本调 hua4，义项敏感)、正经(一本正经/剑术正经本调 jing1)
    "姐夫": "jie3 fu5", "大爷": "da4 ye5", "财主": "cai2 zhu5",
    "娘家": "niang2 jia5", "婆家": "po2 jia5", "头发": "tou2 fa5",
    "胭脂": "yan1 zhi5", "扁担": "bian3 dan5", "衣服": "yi1 fu5",
    "口袋": "kou3 dai5", "行李": "xing2 li5", "月饼": "yue4 bing5",
    "高粱": "gao1 liang5", "风筝": "feng1 zheng5", "膏药": "gao1 yao5",
    "粮食": "liang2 shi5", "核桃": "he2 tao5", "扫把": "sao4 ba5",
    "首饰": "shou3 shi5", "泥鳅": "ni2 qiu5", "蚂蚱": "ma4 zha5",
    "刺猬": "ci4 wei5", "跳蚤": "tiao4 zao5", "答应": "da1 ying5",
    "休息": "xiu1 xi5", "介绍": "jie4 shao5", "耽搁": "dan1 ge5",
    "连累": "lian2 lei5", "得罪": "de2 zui5", "挖苦": "wa1 ku5",
    "吆喝": "yao1 he5", "动弹": "dong4 tan5", "盘缠": "pan2 chan5",
    "倒腾": "dao3 teng5", "糟蹋": "zao1 ta5", "惦记": "dian4 ji5",
    "溜达": "liu1 da5", "裁缝": "cai2 feng5", "翻腾": "fan1 teng5",
    "转悠": "zhuan4 you5", "冒失": "mao4 shi5", "挑剔": "tiao1 ti5",
    "迷糊": "mi2 hu5", "含糊": "han2 hu5", "邋遢": "la1 ta5",
    "窝囊": "wo1 nang5", "玄乎": "xuan2 hu5", "累赘": "lei2 zhui5",
    "牢骚": "lao2 sao5", "小气": "xiao3 qi5", "耷拉": "da1 la5",
    "痛快": "tong4 kuai5", "新鲜": "xin1 xian5", "寒碜": "han2 chen5",
    "拖沓": "tuo1 ta5", "滑溜": "hua2 liu5", "白净": "bai2 jing5",
    "红火": "hong2 huo5", "养活": "yang3 huo5", "生意": "sheng1 yi5",
    "故事": "gu4 shi5", "动静": "dong4 jing5", "队伍": "dui4 wu5",
    "祖宗": "zu3 zong5", "部分": "bu4 fen5", "字号": "zi4 hao5",
    "行当": "hang2 dang5", "差事": "chai1 shi5", "难为": "nan2 wei5",
    "世故": "shi4 gu5", "丧气": "sang4 qi5",
}

# ---- 1. 单字覆盖（经查证确认 pypinyin 默认读音错误）----
load_single_dict({ord("嗯"): "en2"})    # pypinyin 给 n2，非法音节
load_single_dict({ord("挣"): "zheng4"})  # 小说语境=挣钱/挣命 zhèng（挣扎由词组覆盖回 zheng1）
load_single_dict({ord("喦"): "yan2"})    # 吕喦（吕洞宾本名）读 yán，pypinyin 误读 nie4
load_single_dict({ord("\uf979"): "liang2"})  # 兼容区异体"凉"(U+F979，风凉一词)
load_single_dict({ord("颇"): "po1"})    # pypinyin 单字默认 po3（非规范音）；颇只有 pō 一读，大词表词条均为 po1

# ---- 2. 大词组词典（41.3万条，系统性覆盖多音字词组读音）----
if os.path.exists(LARGE_DICT):
    big = {}
    with open(LARGE_DICT, encoding="utf-8") as f:
        for line in f:
            if "\t" not in line:
                continue
            w, p = line.rstrip("\n").split("\t", 1)
            big[w] = [[s] for s in p.split()]
    # 清除大词表中已确证的错误读音词条（"与"无 yu2 音，污染全书 748 处"与人"）
    for bad_word in ("与人", "鱼与熊掌", "鱼与熊掌不可兼得"):
        big.pop(bad_word, None)
    # 词典内同词多条时后条覆盖前条，导致下列词取到错误读音；按本书语境修正：
    big["朝阳"] = [["zhao1"], ["yang2"]]   # 书中全为"朝阳初升/一轮朝阳"(早晨太阳)，非地名义 cháo yáng
    big["朝会"] = [["chao2"], ["hui4"]]     # 朝廷会议，读 cháo huì，非 zhao1 hui4
    # 全量自检(g2pM)发现：大词表"那些"有 na4/nei4 两条，后条 nei4 覆盖正确读音；
    # "什么"长 run 贪心时被切坏成 shi2 mo3。二者显式锁定正确音。
    big["那些"] = [["na4"], ["xie1"]]
    big["什么"] = [["shen2"], ["me5"]]
    # 大词表"刚刚 gang1 gang5"错标轻声；"刚刚"是叠词副词，两字均读 gāng
    big["刚刚"] = [["gang1"], ["gang1"]]
    # "念叨"大词表标 nian4 dao1；规范读轻声 dao5。唠叨/絮叨同。"倒春寒"大词表标 dao3，
    # 规范读 dao4（春寒倒转、反常之义）。"马马虎虎"大词表标 ma3 ma5（次字轻声），
    # 规范叠词读 ma3 ma3，由末尾三声变调层输出 ma2 ma3。
    big["念叨"] = [["nian4"], ["dao5"]]
    big["唠叨"] = [["lao2"], ["dao5"]]
    big["絮叨"] = [["xu4"], ["dao5"]]
    big["倒春寒"] = [["dao4"], ["chun1"], ["han2"]]
    big["马马虎虎"] = [["ma3"], ["ma3"], ["hu1"], ["hu1"]]
    # "木栅"大词表标 mu4 shan1（栅极义），小说里全是"木栅栏/栅栏"读 zhà，修正。
    big["木栅"] = [["mu4"], ["zha4"]]
    # "明白/先生"两类词大词表词条正确（ming2 bai5 / xian1 sheng5），但长 run 被切坏时
    # 走单字默认读成 bai2/sheng1；下面整词锁定 + 字符级兜底双保险。
    big["明白"] = [["ming2"], ["bai5"]]
    big["先生"] = [["xian1"], ["sheng5"]]
    big["说书先生"] = [["shuo1"], ["shu1"], ["xian1"], ["sheng5"]]
    big["教书先生"] = [["jiao1"], ["shu1"], ["xian1"], ["sheng5"]]
    # "思量"大词表错标 si1 liang4，规范是 sī liáng（si1 liang2）；"思考/思索"本调对。
    big["思量"] = [["si1"], ["liang2"]]
    big["思考"] = [["si1"], ["kao3"]]
    big["思索"] = [["si1"], ["suo3"]]
    # "地X"名词词根词，大词表少数错标 de5（地带/地界等），规范"地"读 di4。
    for _dx, _py in (("地带", "dai4"), ("地界", "jie4"), ("地盘", "pan2"),
                     ("地窖", "jiao4"), ("地仙", "xian1"), ("地下", "xia4")):
        big[_dx] = [["di4"], [_py]]
    # "处"名词义(地方/处所)应 chù，大词表错标 chu3；剔除后 pypinyin 默认给 chu4。
    # （下面词组 pypinyin 默认均为 chu4；PHRASES 已覆盖的无需在此列）
    for bad_word in ("一处", "那处", "这处", "有处", "多处", "几处", "两处",
                     "十余处", "十二处", "二十余处", "三十六处", "万余处",
                     "所处", "他处", "佳处", "归处", "下处", "安处", "隐处",
                     "静处", "穷处", "起处", "多处", "底处", "三处合"):
        big.pop(bad_word, None)
    # v25 用户报读错：大词表把"摩挲"标 ma1 sa1（书面语规范 mó suō）、
    # "结结实实"首字标 jie2（规范 jiē）、"好奇"标 hao3（喜好义 hào）、
    # "生发"标 fa4（生长义 fā，非头发 fà）、"万一"经变调层写成 yi4/yi2（词尾本调 yī）。
    big["摩挲"] = [["mo2"], ["suo1"]]
    big["坑蒙拐骗"] = [["keng1"], ["meng1"], ["guai3"], ["pian4"]]
    big["结结实实"] = [["jie1"], ["jie1"], ["shi2"], ["shi2"]]
    big["好奇"] = [["hao4"], ["qi2"]]
    big["生发"] = [["sheng1"], ["fa1"]]
    big["万一"] = [["wan4"], ["yi1"]]
    # 轻声词表（MeloTTS must_neural_tone_words 甄别后吸收）：
    # 取普通话"必读轻声、语义单一、小说朗读适用"的高置信词，末字标 5。
    # 甄别时排除了三类：义项随轻声改变者(东西/地方/多少/过去/大意/大方/下水/
    # 上头/对头/实在/买卖/精神)、MeloTTS 自身误标末字本调者(道士/提防/鸳鸯/
    # 丈夫/计划/蜡烛/石榴/胡同/码头/上司/费用/困难/幸福/报复)、已单独处理者
    # (先生/明白/念叨/小子/心思/思量)。全书增量预览：63 词均由本调或三声变调
    # 残值(dir2)收敛到规范轻声，无反向改动。
    for _w, _py in _NEUTRAL.items():
        big[_w] = [[s] for s in _py.split()]
    load_phrases_dict(big)
    big = None  # 释放内存

# ---- 3. 小说专属词典（后加载，覆盖大词表）----
PHRASES = {
    # 多音词（语境义）
    # 倒 dǎo/dào：pypinyin 单字默认音在这两个高频搭配上恰好两头都错
    "倒是": [["dao4"], ["shi4"]],   # 副词"倒是"dào（1740处误标dǎo）
    "倒海": [["dao3"], ["hai3"]],   # 翻江倒海/搬山倒海，翻倒义dǎo（原文40处误标dào）
    "生角": [["sheng1"], ["jiao3"]],   # 剑来语境=头顶生角，非戏曲行当
    "降妖": [["xiang2"], ["yao1"]],
    "降魔": [["xiang2"], ["mo2"]],
    "降伏": [["xiang2"], ["fu2"]],
    "重来": [["chong2"], ["lai2"]],
    "挣扎": [["zheng1"], ["zha2"]],
    "种秋": [["chong2"], ["qiu1"]],   # 人名：武夫种秋（姓"种"chóng）
    "栝":   [["kuo4"]],
    # 观 guān(观看)/guàn(道观) 区分
    "观主":   [["guan4"], ["zhu3"]],
    "老观主": [["lao3"], ["guan4"], ["zhu3"]],
    "玄都观": [["xuan2"], ["du1"], ["guan4"]],
    "女冠":   [["nv3"], ["guan4"]],
    "道观":   [["dao4"], ["guan4"]],
    # 行 xíng/háng 区分
    "道行":   [["dao4"], ["hang2"]],
    "一行人": [["yi1"], ["hang2"], ["ren2"]],
    "一行字": [["yi1"], ["hang2"], ["zi4"]],
    # 还 huán(归还) 固定词组
    "还以颜色": [["huan2"], ["yi3"], ["yan2"], ["se4"]],
    "还施彼身": [["huan2"], ["shi1"], ["bi3"], ["shen1"]],
    # 大词表错条目修正（一块地=一块土地，dì）
    "一块地": [["yi1"], ["kuai4"], ["di4"]],
    # 剑来专名锁定
    "崔瀺": [["cui1"], ["chan2"]],
    "崔巉": [["cui1"], ["chan2"]],
    "魏檗": [["wei4"], ["bo4"]],
    "阮邛": [["ruan3"], ["qiong2"]],
    "阿良": [["a1"], ["liang2"]],
    "陈清都": [["chen2"], ["qing1"], ["dou1"]],
    "老秀才": [["lao3"], ["xiu4"], ["cai5"]],
    "吕喦": [["lv3"], ["yan2"]],
    # 卷 juàn(名词:卷册/画卷) vs juǎn(动词:卷起/卷袖)。大词表把"第一卷/画卷/万卷"等
    # 名词误标 juǎn，这里整词锁定为 juàn。
    "第一卷": [["di4"], ["yi1"], ["juan4"]],
    "第二卷": [["di4"], ["er4"], ["juan4"]],
    "第三卷": [["di4"], ["san1"], ["juan4"]],
    "画卷": [["hua4"], ["juan4"]],
    "万卷": [["wan4"], ["juan4"]],
    "千万卷": [["qian1"], ["wan4"], ["juan4"]],
    "密卷": [["mi4"], ["juan4"]],
    "书卷": [["shu1"], ["juan4"]],
    "卷轴": [["juan4"], ["zhou2"]],
    "朝阳": [["zhao1"], ["yang2"]],  # 书中全为"朝阳初升"(早晨太阳)，锁定整词避免"当朝"贪心
    # 全量自检(g2pM)发现的大面积错音（非用户逐个报的）
    "什么": [["shen2"], ["me5"]],   # 疑问代词 shén me；长 run 曾被切坏成 shi2 mo3（1885处）
    "那些": [["na4"], ["xie1"]],    # nà xiē；大词表 nei4 错误覆盖（5467处）
    "晃了晃": [["huang4"], ["le5"], ["huang4"]],  # 摇晃 huàng，非 huǎng（690处"晃了晃"）
    # 本轮用户报读错：念叨轻声 dao5 / 倒春寒 dao4 / 马马虎虎 ma3 ma3（变调后 ma2 ma3）
    "念叨": [["nian4"], ["dao5"]],
    "唠叨": [["lao2"], ["dao5"]],
    "絮叨": [["xu4"], ["dao5"]],
    "倒春寒": [["dao4"], ["chun1"], ["han2"]],
    "马马虎虎": [["ma3"], ["ma3"], ["hu1"], ["hu1"]],
    "栅栏": [["zha4"], ["lan2"]],
    "木栅栏": [["mu4"], ["zha4"], ["lan2"]],
    # 本轮：明白/先生轻声统一（切词切坏时兜底）
    "明白": [["ming2"], ["bai5"]],
    "先生": [["xian1"], ["sheng5"]],
    "说书先生": [["shuo1"], ["shu1"], ["xian1"], ["sheng5"]],
    "教书先生": [["jiao1"], ["shu1"], ["xian1"], ["sheng5"]],
    # "小子"（年轻男子/儿子，名词后缀"子"轻声）整词锁定 xiao3 zi5。
    # 大词表 xiao3 zi3 会被末尾三声变调层连读成 xiao2 zi3（用户报"你小子"读成 xiao2 zi3）。
    # 锁定轻声 zi5 后变调层不触发，输出 xiao3 zi5。
    "小子": [["xiao3"], ["zi5"]],
    # "思量/思考/思索"动词（思考义）si1；"思量"大词表错标 liang4，规范 liang2。
    # 加 PHRASES 让 NOVEL_KEYS 块重查覆盖 fix_context 对"思"的 si5 误改。
    "思量": [["si1"], ["liang2"]],
    "思考": [["si1"], ["kao3"]],
    "思索": [["si1"], ["suo3"]],
    # "地X"名词词根词，长 run 里 pypinyin 内置词典给"地"错标 de5，规范 di4。
    "地带": [["di4"], ["dai4"]],
    "地界": [["di4"], ["jie4"]],
    "地盘": [["di4"], ["pan2"]],
    "地窖": [["di4"], ["jiao4"]],
    "地仙": [["di4"], ["xian1"]],
    "地下": [["di4"], ["xia4"]],
    # 处 chù(名词:地方/处所) vs chǔ(动词:处置/处于)。大词表把下列名词义误标 chu3。
    "无处": [["wu2"], ["chu4"]],
    "用处": [["yong4"], ["chu4"]],
    "难处": [["nan2"], ["chu4"]],
    "苦处": [["ku3"], ["chu4"]],
    "好处": [["hao3"], ["chu4"]],
    "他处": [["ta1"], ["chu4"]],
    "佳处": [["jia1"], ["chu4"]],
    "归处": [["gui1"], ["chu4"]],
    "僻静处": [["pi4"], ["jing4"], ["chu4"]],
    "空白处": [["kong4"], ["bai2"], ["chu4"]],
    "细微处": [["xi4"], ["wei1"], ["chu4"]],
    "水穷处": [["shui3"], ["qiong2"], ["chu4"]],
    "于无声处": [["yu2"], ["wu2"], ["sheng1"], ["chu4"]],
    # v25 本轮用户报读错：整词锁定，防止变调层/长 run 贪心切坏。
    "万一": [["wan4"], ["yi1"]],   # "一"在词尾读本调 yī，非 yí/yì
    "摩挲": [["mo2"], ["suo1"]],   # 书面语 mó suō（大词表 ma1 sa1 错）
    "坑蒙拐骗": [["keng1"], ["meng1"], ["guai3"], ["pian4"]],  # 蒙 mēng 欺骗义
    "生发": [["sheng1"], ["fa1"]], # 生长义 fā，非头发 fà
    "好奇": [["hao4"], ["qi2"]],   # 喜好义 hào
    "结结实实": [["jie1"], ["jie1"], ["shi2"], ["shi2"]],      # jiē jiē
    "重新": [["chong2"], ["xin1"]],   # chóng，非 zhòng
    "转身": [["zhuan3"], ["shen1"]],  # zhuǎn，非 zhuàn
    "转头": [["zhuan3"], ["tou2"]],   # zhuǎn，非 zhuàn
    "种桃花": [["zhong4"], ["tao2"], ["hua1"]],  # 种植义 zhòng
    "铺以": [["pu1"], ["yi3"]],       # 铺设义 pū
    "没过多久": [["mei2"], ["guo4"], ["duo1"], ["jiu3"]],
    "没过几天": [["mei2"], ["guo4"], ["ji3"], ["tian1"]],
    # v26 轻声词表：与 big 层同源，long run 切坏时兜底（NOVEL_KEYS 会重查整词）。
    **{_w: [[s] for s in _py.split()] for _w, _py in _NEUTRAL.items()},
}
load_phrases_dict(PHRASES)
# 多字块"处"名词义兜底：长 run 贪心匹配时这些块可能被取到 chu3，
# 输出时按末字"处"改 chu4（不动块内其它读音，保留"一"的变调）。
CHU_NOUN_BLOCKS = {
    "一处", "那处", "这处", "有处", "多处", "几处", "两处", "所处",
    "十余处", "十二处", "二十余处", "三十六处", "万余处", "三百余处",
}
# 需要强制按整词重查的专名/多音词（防止 run 级贪心匹配的词组跨界覆盖）
NOVEL_KEYS = {w for w in PHRASES if len(w) >= 2 and w not in ("栝",)}

# ---- 4. 语境规则 ----
DE5_AFTER = set("慢淡悄静徐猛忽倏骤突轻缓")        # 叠词/副词后"地"→de5
DE_NOUN_SUFFIX = set("方仙界面下上之世间盘位大宝义峰带神足步里底道内点人图支利山灵")

DE_VERB = set(
    "觉打看说晓记使做变写跑走吃玩拿买修学听问找想哭笑爬飞驶懂认追甩跳站坐躺停"
    "讲喊叫骂念读算住干办赢输争抢夺换摸撑扛握托推拉提撞踢踩抓撕扯咬嚼吞咽喝饮"
    "吸喘呼熬忍挨收捡挑担搬抬举端捧扶抱搂拽塞扔丢接送寄递传翻晒晾洗刷擦扫拖蹲"
    "铺盖织缝绣补钉凿挖填铲刨锯撬撬敲砸锤折弯扭掰捏掐戳捅顶压按挤掂试"
    "尝闻嗅瞅瞄瞥瞧瞪盯望视观察阅审批驳答回应答许诺拒绝接受给送卖离"
    "倒腾折腾闹搞弄治调管教指导引带领押运转递交付赔赚花消"
    "省攒储蓄存取借贷租雇请聘招征调遣派"
    "指挥命令吩咐嘱咐叮嘱告通知答复解解释陈述"
    # 补充：X得+补语 常见形容词/动词（吓得/气得/死得/活得/混得/少得可怜/免得/值得/舍得…）
    "吓气急愁忙乐美羞慌疼累饿渴冷热喜惊躁笨蠢嫩死活混杀少免值舍"
)
DE2_AFTER = set("到以知罪分手势利闲空度逞胜救奖名宠志偿当力法体宜计靠意手")
# "满地/遍地/大地..."的"地"是名词（地面/地上）读 di4，不因后接动词变 de5。
# "满地找牙/满地都是血"曾误变 de5。这些前缀后"地"=处所名词。
DI4_NATURE_PREV = set("满遍大天福此原缘草雪泥沙土水冰火山林田城街屋室院墙门河海江湖山")
# 例外："X地"是副词短语时"地"仍读 de5（不因前字在白名单而保持 di4）。
# 按"前两字"判断：开门见山地/光明正大地/汗水地/泪水地/恼火地 等固定短语。
# 注意：天悬火地铺水（对偶"火地"）、最大地盘/强大地仙（名词词根 地盘/地仙）不受影响。
DI4_ADV_EXCLUDE = {"见山", "正大", "汗水", "泪水", "口水", "鼻水", "恼火", "怒火", "上火", "狠命"}
# "得出"两读：可能补语"猜得出/看得出来/拿得出手"de5（后接趋向/动量/语气），
# 实义动词"得出结论/得出答案/得出一个结果"dé2（后接受事宾语）。
DE_CHU_DE5_NEXT = set("来去手出口这那了，。？！个什深浅息身彩眼识")
DE_CHU_DE2_NEXT = set("结答果论一两句数项定案由")
# "猜得出/看得出/想得出/说得出/算得出"=可能补语 de5（前字是感知/思维/言说动词）。
# 与"得出结论/得出答案"(实义 dé chū，得在词首或前字非动词)区分。
DE5_CHU_PREV = set("猜看想说讲认料算测估判瞧瞅听读想推断摸数晓知觉评论”）’\"。！？，、：")
# "心思"两读：名词"念头/想法"（少年心思/各怀心思/一门心思/花花心思/起了心思）"思"读
# 轻声 si5；"心思+形容词谓语"（心思缜密/细腻/急转/微动/活络/单纯/不定/重）"思"读本调 si1。
# 后字是下列形容词/谓语首字时保持 si1，其余（句末/逗号/助词/数量）→ si5。
SI_SI1_PRED = set("缜细急微活单不重深澄纯敏灵巧清透慎密致乱")
# "X心思"名词短语（少年心思/各怀心思/一门心思/花花心思/小心思...）的"心"前有修饰语，
# "思"一律轻声 si5，不受后接形容词影响（区别于"心思缜密"这类"心思"独立作主语）。
XINSI_MODIFIER = set("少怀门花小贼歪闲坏有没起动费黑机私心幼赤")
# "思量/思考/思索"是独立动词（思考义），"思"读本调 si1，不属于"心思"名词短语。
SI_VERB_NEXT = set("量考索")
DE_YU = set("目确标矢")   # 目的/的确/标的/众矢之的 → dì
# "X+得"表"必须"读děi3 的前字（就得/总得/非得/还得/都得/我得/你得/他得…）
DEI3_PREV = set("就总非还都我你他她咱")
DEI3_KEEP_NEXT = DE2_AFTER | {"了", "出"}   # 得到/得以/得出/得逞/得了→保留dé2；得起→de5
# 脏 zàng 仅限器官词（心脏/五脏/内脏/脏腑）；脏活/脏东西/嫌脏等"不干净"义读 zāng
ZANG_ORGAN_PREV = set("心五内肝脾肾肺胰")
# 肚 dǔ 仅限动物胃（鱼肚/毛肚/肚片/肚丝）；"肚子/肚儿"指腹部读 dù
DU_ANIMAL_PREV = set("鱼羊牛猪毛")
# 得de5：V得+趋向补语（配上/顾上/拦住/耐得住），jieba 常把"V得"切整词使决策层够不到，
# 下沉到字符级。前字是模态/否定/形容词时跳过（不得/只得/难得/不好）。
DE5_COMPL_NEXT = set("上下住起")
DE5_COMPL_PREV_SKIP = set("不没只须得可难好很太最够能会要将才就还都我又被让叫给")
# "过得+程度/状态补语"读 de5（过得好/过得如何/过得悠哉）；排除"功过得失"(dé)
GUO_DE5_NEXT = set("好很更比不如何还太去那真可没挺怎舒咋越像半事手十悠其并让惨顺")
# "种种"两读：①形容词叠词"种种往事/种种因"(各种各样)→zhong2 zhong3（首字三声变调）
# ②动词"种X"重叠"没事种种地/种种花/种种田"(种一种地)→zhong4 zhong5（次字轻声）
# 靠后接受事判定，排除"因果"(佛语种种因/果)和"地里"(各种地方义)。
ZHONG_VERB_REDUPL_OBJ = set("地田花菜树苗禾谷麦稻粟瓜果")
# "一种花果/某种花卉/各种花草/种种因果"里的"种"是量词/种类 zhǒng，不是种植 zhòng。
# 前字是数量词、指示词或另一个"种"（叠词"种种"）时，保持 zhong3 交给后续规则处理。
ZHONG_QUANT_PREV = set("一某这那几各两三四五六七八九十多每半数整同别该")

# 倒 dǎo(倒下/倒塌/倒霉) vs dào(倒是/倒退/倾倒/反倒)。大词表与 pypinyin 默认把
# 大量"倒下义"标成 dao4（如"摇钱树都倒了/倒在血泊/后仰倒去/倒了八辈子霉"），这里
# 按语境补回 dao3。只做高置信度的 dao4->dao3 补正，不反向改已正确的 dao3。
DAO3_NEXT = set("下塌毙伏灶霉台闭运腾卖手")   # 倒塌/倒下/倒毙/倒伏/倒灶/倒霉/倒台/倒闭/倒运/倒腾/倒卖/倒手
DAO3_PREV = set("摔跌倒扑推撞绊压撂难问迷栽歪倾拉拜")  # 摔倒/跌倒/推倒/难倒/问倒/颠倒/拉倒...
DAO4_NEXT = set("是也退车飞出入水酒茶满灌流竖掠滑转序影立")  # 副词/倾倒/反向义 -> dao4 保留
LIQ_CONTAINER = set("碗杯壶瓶盅勺盆桶坛罐缸")   # 倾倒容器 -> dao4
LIQ = set("茶酒水汤酿液")
DAO_TIME = ("时辰", "一阵", "半天", "一会儿", "一炷香", "七八分", "两成", "少得", "最少")
DAO3_ZAI = set("血地床雪草大片泥水椅怀街板")   # 倒在X(倒下义)

# 只 zhī(量词:一只/那只/提着只/有只) vs zhǐ(副词:只是/只有/只要/只能)。
# pypinyin 默认单字给 zhi3，decide_zhi 只处理 cur==zhi1 的情况，量词"只"从未被改回 zhi1。
# 下沉到字符级：前字是数词/指示词/有/着 且后字非副词 -> zhi1。
ZHI_QUANT_PREV = set("一两三四五六七八九十百千万几这那有着整剩某另数半全双")
ZHI_ADV_NEXT = set("是要能说不会得好管需见觉剩因在可看知当差敢等留想讲提做给让叫用过去来回起只身言语")
# 为 wéi(作为/称为/成为/认为/称为) vs wèi(为了/因为/为何/为此)。
# "为"读 wei4 且前字是下列动词/动词性后缀 -> wei2；前字"因/是/为"等保持 wei4。
WEI2_PREV = set("呼称成认作长化升定赞可许谓选拜封")
WEI2_PREV2 = {"称呼", "号称", "自称", "堪称", "尊称", "简称", "称为"}
# "称X为Y/称呼X为Y"结构：X 是代词或短词，隔开了"称"与"为"（称这里为大学士坊/
# 称呼对方为刘先生/被陈平安称呼为阮师傅）。往前 5 字内出现"称/呼/谓"即判 wei2。
WEI2_CALL_PREV = set("称呼谓")
# 抽象方位词"名义上/实际上/表面上/原则上/基本上/总体上"的"上"读轻声 shang5
# （用户确认），具体名词方位词(路上/身上/桌上/山上)保持 shang4 不动。
SHANG5_WORDS = {"名义上", "实际上", "表面上", "原则上", "基本上", "总体上"}

def fix_context(chars, py):
    """语境修正：地/得/的/观/行/还"""
    n = len(chars)
    out = list(py)
    # 预修正：脏/肚（须先于"一/不"变调，让变调读到修正后的音）
    for i, ch in enumerate(chars):
        if ch == "什" and out[i] == "shi2" and i+1 < n and chars[i+1] == "么":
            # "什么样的"长 run 贪心漏网：整词"什么"未命中时退回单字 shi2
            out[i] = "shen2"
        elif ch == "么" and out[i] == "mo3" and i > 0 and chars[i-1] == "什":
            out[i] = "me5"
        elif ch == "刚" and out[i] == "gang5" and i > 0 and chars[i-1] == "刚":
            # 大词表"刚刚 gang1 gang5"错标轻声；两字均 gāng（长 run 被切坏时兜底）
            out[i] = "gang1"
        elif ch == "叨" and out[i] == "dao1" and i > 0 and chars[i-1] in "念唠絮":
            # 念叨/唠叨/絮叨：词尾轻声 dao5（长 run 被切坏、整词未命中时兜底）
            out[i] = "dao5"
        elif ch == "栅" and out[i] == "shan1":
            # 小说里"栅"全是栅栏义 zhà，非栅极 shān（长 run 切坏时兜底）
            out[i] = "zha4"
        elif ch == "白" and out[i] == "bai2" and i > 0 and chars[i-1] == "明":
            # "明白"轻声 ming2 bai5（长 run 切坏成单字 bai2 时兜底）
            out[i] = "bai5"
        elif ch == "生" and out[i] == "sheng1" and i > 0 and chars[i-1] == "先":
            # "先生/说书先生/教书先生"轻声 xian1 sheng5（切坏成 sheng1 时兜底）
            out[i] = "sheng5"
        elif ch == "思" and out[i] == "si1" and i > 0 and chars[i-1] == "心":
            # "心思"名词(念头/想法)读轻声 si5（少年心思/各怀心思/一门心思/花花心思/
            # 起了心思）；"心思+形容词谓语"(缜密/细腻/急转/微动/活络/单纯/不定/重)
            # 的"思"读本调 si1，与用户确认的"心思缜密"区分。
            nxt_c = chars[i+1] if i+1 < n else ""
            prev2 = chars[i-2] if i >= 2 else ""
            prev32 = "".join(chars[i-3:i-1]) if i >= 3 else ""
            # "思量/思考/思索"动词的"思"读 si1，不当"心思"名词处理
            if nxt_c in SI_VERB_NEXT:
                continue
            if (prev2 in XINSI_MODIFIER or prev32 in ("少年", "老年")
                    or nxt_c not in SI_SI1_PRED):
                out[i] = "si5"
        elif ch == "只" and out[i] in ("zhi3", "zhi2"):
            # 量词"只"zhī：提着只鱼篓/有只俗称/那只碗/两只袋子。前字数词/指示词/有/着，
            # 后字非副词（排除"只是/只有/只要/只能"等副词读 zhi3）。
            prev = chars[i-1] if i > 0 else ""
            nxt = chars[i+1] if i+1 < n else ""
            if prev in ZHI_QUANT_PREV and nxt not in ZHI_ADV_NEXT:
                out[i] = "zhi1"
        elif ch == "为" and out[i] == "wei4":
            # "作为/称为/成为/认为/成长为/称呼为/炼化为"读 wéi2（切词切坏走单字时兜底）。
            # 排除"因为/为了/为何/为此/是为了"（前字 因/是/为 等保持 wèi4）。
            prev = chars[i-1] if i > 0 else ""
            prev2 = "".join(chars[i-2:i]) if i >= 2 else ""
            prev5 = "".join(chars[max(0, i-5):i])
            has_call = any(c in WEI2_CALL_PREV for c in prev5) and "因" not in prev5[-2:]
            if prev not in "因是为着" and (prev in WEI2_PREV or prev2 in WEI2_PREV2 or has_call):
                out[i] = "wei2"
        elif ch == "上" and out[i] == "shang4" and i >= 2:
            # 抽象方位词"名义上/实际上/表面上..."的"上"读轻声 shang5（用户确认）
            if "".join(chars[i-2:i+1]) in SHANG5_WORDS:
                out[i] = "shang5"
        elif ch == "脏" and out[i] == "zang4":
            prev = chars[i-1] if i > 0 else ""
            nxt = chars[i+1] if i+1 < n else ""
            if prev not in ZANG_ORGAN_PREV and nxt != "腑":
                out[i] = "zang1"
        elif ch == "肚" and out[i] == "du3":
            prev = chars[i-1] if i > 0 else ""
            nxt = chars[i+1] if i+1 < n else ""
            if nxt in ("子", "儿") and prev not in DU_ANIMAL_PREV:
                out[i] = "du4"
        elif ch == "肚" and out[i] == "du4":
            # "牛毛肚"等动物胃：毛肚前再有动物名时仍读 dǔ
            if i >= 2 and chars[i-1] == "毛" and chars[i-2] in "牛羊猪":
                out[i] = "du3"
        elif ch == "了" and out[i] == "liao3" and i >= 2 \
                and chars[i-1] == "好" and chars[i-2] in "说约讲谈定商":
            # "说好了/约好了/讲好了"的"了"是动态助词 le5。jieba 把"了解"切成
            # "了解"整词时单字决策层够不到，下沉到字符级（"说好了解签加写符一起"
            # 曾被标 shuo1 hao2 liao2 jie3...；改 le5 后三声变调链断开，"好"自动 hao3）。
            out[i] = "le5"
        elif ch == "没" and out[i] == "mo4" and i+1 < n and chars[i+1] == "过":
            # "没过X"两读：没过多久/没过上一天/还没过完/没过一年 = méi（没有过）；
            # 水位"逐渐没过陈平安"= mò（淹没）。按前字副词 + 后字量词/趋向判定，
            # 淹没义前字是"渐/水/潮"等，不在副词集且后字是人名，保持 mo4。
            prev_c = chars[i-1] if i > 0 else ""
            nxt2 = chars[i+2] if i+2 < n else ""
            if nxt2 in "多几半两三四十数整上完了一剑" or prev_c in "就还都也未曾从":
                out[i] = "mei2"
        elif ch == "铺" and out[i] == "pu4" and i+1 < n \
                and chars[i+1] in "以设垫盖展开满在着了下上床路被陈":
            # 铺设义 pū（多铺以青石板/铺床/铺垫/铺展）；店铺义 pù（药铺/铺子/铁匠铺）不动。
            out[i] = "pu1"
        elif ch == "蒙" and out[i] == "meng2" and i > 0 and chars[i-1] == "坑" \
                and i+1 < n and chars[i+1] == "拐":
            # "坑蒙拐骗"的"蒙"是欺骗义 mēng（非 méng 蒙昧）；
            # 该词被 jieba 切成单字块，整词词典够不到，下沉字符级。
            out[i] = "meng1"
        elif ch == "重" and out[i] in ("chong2", "zhong4") and i+3 < n \
                and chars[i+1] == "重" and chars[i+2] == "关" and chars[i+3] in "上着了":
            # "重重关上大门/啪一下重重关上门"= 用力地 zhòng zhòng（用户确认）；
            # "重重关隘"(一层层)仍读 chóng chóng，不受影响。
            out[i] = "zhong4"
            out[i+1] = "zhong4"
        elif ch == "种" and out[i] == "zhong3" and i+1 < n \
                and chars[i+1] in "桃花李杏瓜菜田地稻麦谷苗木禾果粟" \
                and (i == 0 or chars[i-1] not in ZHONG_QUANT_PREV and chars[i-1] != "种"):
            # 种植动词 zhòng（君家种桃花/种花/种田）；种子、种类等名词义 zhǒng 不动。
            # 排除"一种花果/某种花卉/各种花草"（前字数量/指示词）和"种种因果"（叠词）。
            out[i] = "zhong4"
        elif ch == "种" and out[i] == "zhong3" and i+1 < n and chars[i+1] == "种":
            # "种种"两读判定（须早于三声变调，让变调读到最终音）：
            # 动词"种X"重叠→zhong4 zhong5（没事种种地/种种花/种种田）；
            # 形容词叠词"各种各样"→保持 zhong3（交变调层处理成 zhong2）。
            obj = chars[i+2] if i+2 < n else ""
            obj2 = chars[i+3] if i+3 < n else ""
            if obj in ZHONG_VERB_REDUPL_OBJ and obj not in "因果" and obj2 != "里":
                out[i] = "zhong4"      # 第一个种：动词 zhòng
                out[i+1] = "zhong5"    # 第二个种：重叠轻声
    for i, ch in enumerate(chars):
        if not out[i]:
            continue
        prev = chars[i-1] if i > 0 else ""
        nxt = chars[i+1] if i + 1 < n else ""
        nxt2 = chars[i+2] if i + 2 < n else ""
        if ch == "地" and out[i] == "di4":
            if not nxt or nxt in DE_NOUN_SUFFIX:
                continue
            # "满地找牙/满地都是血"的"地"是处所名词 di4，不因后接动词变 de5
            # 但"开门见山地/光明正大地/汗水地/恼火地"是副词短语，前两字命中排除集时仍变 de5
            prev2 = chars[i-2] if i >= 2 else ""
            if prev in DI4_NATURE_PREV and prev2 + prev not in DI4_ADV_EXCLUDE:
                continue
            if prev in DE5_AFTER:
                out[i] = "de5"
            elif nxt in DE_VERB:
                out[i] = "de5"
        elif ch == "得":
            # 不依赖原始值（大词表可能直接给 de5/dei3）
            if nxt == "起":
                out[i] = "de5"          # V得起 huán de qǐ / 买得起
            elif prev in DEI3_PREV and nxt not in DEI3_KEEP_NEXT:
                out[i] = "dei3"         # 就得/总得/还得/都得/我得(必须)
            elif prev == "少" and nxt == "有":
                out[i] = "dei3"         # 最少得有
            elif out[i] == "de2" and nxt == "出" and prev in DE5_CHU_PREV:
                out[i] = "de5"          # 猜得出/看得出/想得出/说得出口（可能补语）
            elif out[i] == "de2" and (
                (nxt in DE5_COMPL_NEXT and prev and prev not in DE5_COMPL_PREV_SKIP)
                or (prev == "过" and (i < 2 or chars[i-2] != "功") and nxt in GUO_DE5_NEXT)
            ):
                # V得+趋向补语 / 过得+状态补语 → de5（补语标记）
                out[i] = "de5"
            elif prev in DE_VERB and nxt not in DE2_AFTER:
                out[i] = "de5"
        elif ch == "的" and out[i] == "di4" and prev and prev not in DE_YU:
            out[i] = "de5"
        elif ch == "观" and out[i] == "guan1" and nxt == "主":
            out[i] = "guan4"
        elif ch == "行" and out[i] == "xing2" and prev == "一" and nxt in ("人", "字"):
            out[i] = "hang2"
        elif ch == "还" and out[i] == "hai2":
            if nxt == "回":              # 还回(huán)去/来
                out[i] = "huan2"
            elif nxt == "以" and nxt2 == "颜":   # 还以颜色
                out[i] = "huan2"
            elif prev in ("偿", "归", "返") :
                out[i] = "huan2"         # 偿还/归还/返还未成词时兜底
        elif ch == "还" and out[i] == "huan2":
            # 全量自检发现：部分副词"还"(hái)被 pypinyin 误标 huán。
            # 后字是这些副词搭配时改回 hái（还顾得上/还伤了/还在/还来得及）。
            if nxt in "顾伤在得有是能会要想觉变又只:" and prev not in ("偿", "归", "返", "交"):
                out[i] = "hai2"
        elif ch == "朝" and out[i] == "zhao1":
            # 朝廷/朝会义读 cháo；早晨义(朝阳/朝霞/朝露/朝夕/今朝)保持 zhāo
            if nxt in "会廷堂政臣野代贡聘仪班列议旨令纲贺参拜":
                out[i] = "chao2"
        elif ch == "倒" and out[i] == "dao4":
            # 倒下/倒塌/倒霉义 dǎo：大词表与 pypinyin 默认多标 dao4，按语境补回 dao3。
            # 只补高置信度场景，倾倒/副词/反向义(倒是/倒退/倒入...)保持 dao4。
            nxt2 = chars[i+2] if i + 2 < n else ""
            if nxt == "春" and nxt2 == "寒":        # 倒春寒读 dao4（用户确认）
                pass
            elif nxt in DAO4_NEXT:                  # 倒是/倒退/倒出/倒灌/倒立...保持
                pass
            elif nxt in DAO3_NEXT:                  # 倒塌/倒下/倒毙/倒霉/倒腾...
                out[i] = "dao3"
            elif prev in DAO3_PREV:                 # 摔倒/推倒/难倒/颠倒/拉倒...
                out[i] = "dao3"
            elif prev == "东" and nxt == "西":       # 东倒西歪
                out[i] = "dao3"
            elif nxt == "在" and nxt2 in DAO3_ZAI:  # 倒在血泊/地上/床上
                out[i] = "dao3"
            elif nxt == "去" and prev in "后仰斜栽歪跌坐":  # 向后/后仰倒去
                out[i] = "dao3"
            elif nxt == "了":
                window = "".join(chars[i+2:i+7])
                # 倾倒义保持 dao4：倒了一碗酒/倒了些茶/倒水倒了一个时辰/倒了七八分满
                if (any(c in LIQ_CONTAINER for c in window) or any(c in LIQ for c in window)
                        or any(t in window for t in DAO_TIME) or "手心" in window
                        or "身前" in window or "掌心" in window or window.startswith("些")):
                    pass
                else:                                # 其余"倒了"=倒下义 dao3
                    out[i] = "dao3"
        elif ch == "教" and out[i] == "jiao4":
            # 传授知识技能 jiāo vs 教育/宗教/教训/使令 jiào。
            # pypinyin 与大词表(及 g2pM)都把传授义误标 jiào，这里按语境修正。
            newpy = decide_pinyin.decide_jiao(i, chars)
            if newpy:
                out[i] = newpy
        elif ch == "一" and out[i] == "yi1":
            # 连读变调：后字去声->yi2，非去声->yi4；序数/词尾->yi1。
            # "万"加入排除集："万一"的"一"是词尾，读本调 yī（曾被误变成 yi4/yi2）。
            if prev not in ("第", "初", "十", "廿", "卅", "百", "千", "一", "万") and nxt != "一":
                nt = _next_tone(out, i)
                if nt == "4":
                    out[i] = "yi2"
                elif nt in ("1", "2", "3"):
                    out[i] = "yi4"
        elif ch == "不" and out[i] in ("bu4", "bu1"):
            # 连读变调：后字去声->bu2
            if _next_tone(out, i) == "4":
                out[i] = "bu2"
    return out

def tone3_sandhi(py, chars=None):
    """全书通用三声连读变调：连续两个三声字，前字变阳平(3→2)，从左到右链式。
    严格按数字调朗读时须写实际变调（如 找你 zhao3 ni3→zhao2 ni3、很好 hen3 hao3→hen2 hao3）。
    - 轻声(5)、非三声不触发；dei3（必须义"得"，总得/就得）是锁定读音，
      既不变它、也不让它触发前字变调，避免破坏前几轮修复。
    - "种"读 zhong3 时锁定不变调：zhong2 不是"种"的规范读音，作为注音标注会被
      当成错音（各种/一种/这种/种子/种种等），且 v19 基线里本就无 zhong2。
    - 须在所有读音决策（语境修正/决策层/整词重查/块兜底）之后调用，基于最终读音。
    """
    out = list(py)
    for i in range(len(out) - 1):
        a, b = out[i], out[i + 1]
        if not a or not b:
            continue
        if a == "dei3" or b == "dei3":
            continue
        if a == "zhong3" and chars is not None and i < len(chars) and chars[i] == "种":
            # 例外：叠词"种种"——第一个"种"后接的也是"种"(zhong3)，属同类三声连读，
            # 应正常变 zhong2（用户明确要求"种种"首字 zhong2）。其余"各种/一种/
            # 这种/种子"的"种"锁定 zhong3（zhong2 非其规范音，会被当错音）。
            if not (i + 1 < len(chars) and chars[i + 1] == "种"):
                continue
        if a == "zhi3" and chars is not None and i < len(chars) and chars[i] == "指" \
                and i > 0 and chars[i-1] == "手":
            # "手指"是完整双音节词(shou3 zhi3)，尾字"指"不该与后一词的字跨词连读
            # 变调成 zhi2（用手指点了点/手指抵住/手指捻住/手指抹过/手指指向）。
            # 与"种"同理：zhi2 在此不是规范标注音，锁定 zhi3。
            # 注意"双指/拇指/五指/屈指"的 zhi2 是正确连读变调，前字非"手"不受影响。
            continue
        if a == "ni3" and chars is not None and i < len(chars) and chars[i] == "你" \
                and i + 2 < len(chars) and chars[i+1] == "死" and chars[i+2] == "鬼":
            # "你死鬼爹娘"是骂人话，"你"读本调 nǐ，不与后面的"死"跨词连读变 ni2。
            # 全书其余"你"+三声字(你可/你也/你有...)的 ni2 是正确三声变调，保持不动。
            continue
        if a.endswith("3") and b.endswith("3"):
            out[i] = a[:-1] + "2"
    return out

def _next_tone(out, i):
    """取 i 之后第一个有效音节声调（1-5），无则 None。"""
    for j in range(i+1, min(i+4, len(out))):
        s = out[j]
        if s and len(s) >= 2 and s[-1] in "12345":
            return s[-1]
    return None

def annotate_run(run):
    chars = list(run)
    py = [item[0] for item in pinyin(
        run, style=Style.TONE3, heteronym=False,
        neutral_tone_with_five=True, v_to_u=False, errors=lambda x: [""],
    )]
    if len(py) != len(run):
        return run
    py = fix_context(chars, py)

    # 先记录 jieba 分块的 (起始, 长度, 词)
    words = []
    p = 0
    for word in jieba.lcut(run):
        words.append((p, len(word), word))
        p += len(word)

    # 高频虚词决策层：只对"单字成块"的位置覆盖（多字块是词典词，读音已可靠）
    single_pos = {start for start, k, _ in words if k == 1}
    # "得"需要 jieba 词性判据（结构助词 ud + 单独成词 = 补语 de5）。
    # 只对含"得"且有单字块"得"的 run 计算词性，避免全书无谓开销。
    de_pos_info = {}
    if "得" in chars and any(chars[s] == "得" for s in single_pos):
        p = 0
        for w, flag in pseg.cut(run):
            for j in range(len(w)):
                de_pos_info[p + j] = (flag, len(w), j)
            p += len(w)
    for start in single_pos:
        ch = chars[start]
        decider = decide_pinyin.DECIDE.get(ch)
        if decider:
            newpy = decider(start, chars, py[start])
            if newpy:
                py[start] = newpy
        extra_decider = decide_pinyin.DECIDE_EXTRA.get(ch)
        if extra_decider:
            newpy = extra_decider(start, chars, py[start], de_pos_info.get(start))
            if newpy:
                py[start] = newpy

    # 先把块级覆盖（专名整词重查 / X处兜底）应用回 py，让三声变调读到最终读音。
    # 变调是语音层规则，必须基于相邻字的实际读音，故放在所有词典/决策之后。
    for start, k, word in words:
        part = py[start:start + k]
        if len(part) != k:
            continue
        if word in NOVEL_KEYS:
            wp = [item[0] for item in pinyin(
                word, style=Style.TONE3, heteronym=False,
                neutral_tone_with_five=True, v_to_u=False, errors=lambda x: [""],
            )]
            if len(wp) == k and all(SYL.match(s) for s in wp):
                py[start:start + k] = wp
        if word in CHU_NOUN_BLOCKS and py[start + k - 1] == "chu3":
            py[start + k - 1] = "chu4"

    # 全书通用三声连读变调（基于最终读音，跨块边界自然处理：块间无标点的相邻字也变）
    py = tone3_sandhi(py, chars)

    out = []
    for start, k, word in words:
        part = py[start:start + k]
        if len(part) != k:
            out.append(word)
            continue
        for i in range(0, k, MAX_WORD):
            w, p = word[i:i+MAX_WORD], part[i:i+MAX_WORD]
            if all(SYL.match(s) for s in p):
                out.append("[[" + w + "|" + " ".join(p) + "]]")
            else:
                out.append(w)
    return "".join(out)

def annotate_line(line):
    return HAN.sub(lambda m: annotate_run(m.group(0)), line)

def main(src, dst, report_every=20000):
    n = 0
    with open(src, "r", encoding="utf-8", newline="") as fin, \
         open(dst, "w", encoding="utf-8", newline="") as fout:
        for line in fin:
            fout.write(annotate_line(line))
            n += 1
            if n % report_every == 0:
                print(f"processed {n} lines", flush=True)
    print(f"DONE {n} lines -> {dst}", flush=True)

if __name__ == "__main__":
    if len(sys.argv) not in (3, 4):
        print("usage: annotate_tts.py SRC DST [REPORT_EVERY]", file=sys.stderr)
        sys.exit(2)
    main(sys.argv[1], sys.argv[2],
         int(sys.argv[3]) if len(sys.argv) == 4 else 20000)
