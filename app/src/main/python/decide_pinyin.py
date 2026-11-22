# -*- coding: utf-8 -*-
"""高频虚词语境决策层（保守版：只处理数据铁证的大规模错音）。

只对 6 个字生效——pypinyin 在这些字上把助词/副词误读成另一读音，
且词组词典因分词拆开而覆盖不到。其余字 pypinyin 大体正确，不动以免误伤。

  的: pypinyin 误读 di2/di1/di4 -> 助词 de5
  了: pypinyin 误读 liao3 -> 多数应为 le5（了事/了无/了解等真liao3例外）
  更: pypinyin 误读 geng1 -> 副词 geng4（三更/变更等真geng1例外）
  曾: pypinyin 误读 zeng1 -> 副词 ceng2（曾掖/曾祖等真zeng1例外）
  和: pypinyin 误读 huo2/huo4 -> 连词 he2（和面/和稀泥等真huo例外）
  着: pypinyin 误读 zhuo2 -> 动态助词 zhe5（着凉/着火等真zhuo/zháo例外）

用法: decide(i, chars, cur) -> 修正读音 or None(不修改)
"""
import re

def decide_de(i, chars, cur):
    """的：单字块 pypinyin 给 dí/dì 几乎都是助词误读 -> de5
       "目的/的确"作为词会被切成整体块，不会到这里；
       这里出现的都是"慈眉善目的/真正的确凿"这类，一律 de5"""
    if cur in ("di2", "di1", "di4"):
        return "de5"
    return None

# 了读liǎo的成词：后接这些字构成"了X"
LIAO_NEXT2 = {"无", "解", "结", "断"}       # 了无/了解/了结/了断 -> liao3
LIAO_REFIX = {"受", "免"}                    # 受不了/免不了 -> liao3
# "了不得/了不起/一了百了"是整词块，不会到单字决策；"了事"后接"事"
def decide_le(i, chars, cur):
    if cur != "liao3":
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    nxt2 = chars[i+2] if i+2 < len(chars) else ""
    # 真正的 liǎo：了无/了解/了结/了断/了事/受不了/免不了/了不得
    if nxt == "无" and nxt2 in ("数", "奈", "非"):  # "斗了无数年"是 le5
        return "le5"
    # "了+解X 名词"（掰碎了解释/找到了解忧/吃了解馋/当成了解闷/给出了解释）：
    # "了"是动态助词 le5，"解X"才是动词。此类曾被误当成"了解 liǎo"读成 liao3/liao2。
    # 真"了解"作动词时"解"后接的是情况/底细/人心等，不在此白名单。
    if nxt == "解" and nxt2 in "释忧馋闷渴恨嘲气颐":
        return "le5"
    if nxt in LIAO_NEXT2 or nxt == "事" or prev in LIAO_REFIX:
        return "liao3"   # 保持
    if nxt == "不" and nxt2 == "得":    # 了不得
        return "liao3"
    if prev == "一" and nxt == "了":    # 一了百了
        return "liao3"
    # 其余（说了不少/好了不少/算了事/出现了一...）全是 le5
    return "le5"

# 更读gēng：三更/董三更/变更/更改/更新/更替/更漏/更夫/少不更事
GENG1_PREV = {"三", "变", "打"}
GENG1_NEXT = {"改", "新", "替", "换", "迭", "漏", "夫"}
def decide_geng(i, chars, cur):
    if cur != "geng1":
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    if prev in GENG1_PREV or nxt in GENG1_NEXT:
        return "geng1"   # 保持
    return "geng4"       # 更害怕/更高/更直接/更生分

# 曾读zēng：姓氏"曾掖"、曾祖、曾孙；其余"也曾/可曾/曾经"读céng
ZENG1_NEXT = {"祖", "孙", "掖"}
ZENG1_SKIP_PREV = {"也", "可", "未", "何", "不", "曾"}  # 也曾/可曾/未曾 必是ceng2
def decide_zeng(i, chars, cur):
    if cur != "zeng1":
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    if prev in ZENG1_SKIP_PREV:
        return "ceng2"
    if nxt in ZENG1_NEXT:
        return "zeng1"   # 曾掖/曾祖/曾孙
    return "ceng2"       # 曾经/曾到/曾问

# 和读huó/huò：和面/和泥/和稀泥/和药(搅拌)；其余连词hé
def decide_he(i, chars, cur):
    if cur not in ("huo2", "huo4", "hu2"):
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    nxt2 = chars[i+2] if i+2 < len(chars) else ""
    # 和面/和泥/和药(动词搅拌) - 后接单纯食材字；排除"和药方/和泥瓶巷"这类连词
    if nxt in ("面", "泥", "药") and nxt2 not in ("瓶", "铺", "家", "人", "丸", "方", "材", "剂", "房"):
        return "huo2"
    if nxt2 == "稀" and nxt == "稀":    # 和稀泥
        return "huo4"
    return "he2"   # 和泥瓶巷/农家和药家/和顾璨 -> 连词

# 着读zhuó：动态助词(望着/笑着/盯着/掰着)应zhe5；着凉/着火/着急zháo、着落zhuó保留
ZHAO2_NEXT = {"凉", "火", "急", "迷", "魔", "地"}   # 着凉/着火/着急/着迷/着地
ZHUO2_KEEP_NEXT = {"落", "装", "陆", "色"}          # 着落/着装/着陆/着色
# 动作动词作前字时"着"是动态助词zhe5（盯着火候/望着火光，不是"着火"）
ZHE5_VERB_PREV = set(
    "盯望笑看掰揉攥瞧瞪眨帮量带拧陪翻擦念睁摇晃耷掐捏抚摸举抬按压抓扯拽"
    "使唤吃喝穿戴跟随守呆立停靠坐躺睡醒漂浮悬挂"
)
def decide_zhe(i, chars, cur):
    if cur not in ("zhuo2", "zhao2"):
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    # 动作动词 + 着 -> 必是动态助词 zhe5（覆盖"盯着火候"这类假着火）
    if prev in ZHE5_VERB_PREV:
        return "zhe5"
    if cur == "zhao2":
        return "zhao2"   # pypinyin判zháo的，多为找着/着火/着急，保留
    if nxt in ZHAO2_NEXT:
        return "zhao2"
    if nxt in ZHUO2_KEEP_NEXT or prev == "附":
        return "zhuo2"   # 着落/附着
    return "zhe5"        # 望着/笑着/盯着/揉着/掰着/攥着

# 都读dū：玄都/酆都/都城/京都/帝都/都督/首都/大都/成都/都护；副词"都会/都是"读dōu
DU_PREV = {"玄", "酆", "京", "帝", "首", "大", "成", "江", "都", "旧"}
DU_NEXT = {"城", "督", "护", "观", "门", "尉"}
def decide_dou(i, chars, cur):
    if cur != "du1":
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    if prev in DU_PREV or nxt in DU_NEXT:
        return "du1"   # 玄都观/酆都/都城/都督
    return "dou1"      # 都会/都是/都+X

# 只读zhī：量词"一只/两只/那支/提着只/有只"；副词"只在/只是/只有/不只/只此"读zhǐ
ZHI1_PREV = {"一", "两", "三", "四", "五", "六", "七", "八", "九", "十", "几",
             "这", "那", "数", "整", "有", "着", "剩", "某", "另", "半", "全", "双"}
ZHI1_NEXT = {"身", "言", "语", "眼", "脚", "手"}
# 副词"只"后接的动词/助词（这些前字即使像量词语境也不改 zhi1）
ZHI_ADV_NEXT = set("是要能说不会得好管需见觉剩因在可看知当差敢等留想讲提做给让叫用过去来回起身言语只")
def decide_zhi(i, chars, cur):
    # 量词"只"：pypinyin 单字默认给 zhi3 时，fix_context 已按字符级改 zhi1 到这里；
    # 若此处 cur 已是 zhi1 且是量词语境（前字数词/有/着 且后字非副词），保持 zhi1，
    # 不要按旧逻辑（ZHI1_PREV 不含"有/着"）又改回 zhi3。
    if cur == "zhi1":
        prev = chars[i-1] if i > 0 else ""
        nxt = chars[i+1] if i+1 < len(chars) else ""
        if prev in ZHI1_PREV or nxt in ZHI1_NEXT:
            return "zhi1"   # 一只/两只/提着只/有只/只身/只言
        return "zhi3"       # 只在/只是/只有/只此/不只
    # cur 非 zhi1（大词表可能给 zhi3/zhi2）时：量词语境补回 zhi1
    if cur in ("zhi3", "zhi2"):
        prev = chars[i-1] if i > 0 else ""
        nxt = chars[i+1] if i+1 < len(chars) else ""
        if prev in ZHI1_PREV and nxt not in ZHI_ADV_NEXT:
            return "zhi1"
    return None

# 与 yǔ/yù："与"在普通话里只有 yu3(介词/连词"和、跟、给")、yu4(参与) 两读，
# 根本没有 yu2。大词表错误词条"与人 yu2 ren2"污染全书 748 处 -> yu3。
def decide_yu(i, chars, cur):
    if cur == "yu2":
        return "yu3"
    return None


# 得：语法位置决策（数据驱动，替代枚举动词的补丁模式）。
#   dé2 = 实义动词"得到/获得/能够"（得道/得见/证得/得去/上得了台面）
#   de5 = 结构助词补语标记（摔得七荤八素/收拾得干净/畏惧得肝胆欲裂）
#   děi3 = 助动词"必须/需要"（还得/就得/你得/非得）
# 铁证：最终产物 4777 个单字块 de2 中，4218 个被 jieba 标为 ud 且"得"单独成词，
#       全是补语助词，应读 de5。这是语法判据，不依赖枚举动词。
# 参数 extra: (jieba词性flag, 该字词长, '得'在词内idx)；仅当"得"单独成词(len1,idx0)且flag=='ud'
#   时判为补语 de5。成对 modal 前字（还得/就得/...）由 fix_context 的 DEI3_PREV 先处理，
#   不会走到这里；这里只兜底"动词/形容词+得+补语"。
def decide_de_modal(i, chars, cur, extra=None):
    if cur != "de2":
        return None
    if extra is None:
        return None
    flag, wlen, idx = extra
    # modal 前字（还得/就得/你得/可得/又得…）交回 fix_context 的 DEI3_PREV 规则，
    # 这里不动，避免把"必须"义误改 de5
    prev = chars[i-1] if i > 0 else ""
    if prev in set("就总非还都我你他她咱"):
        return None
    if flag == "ud" and wlen == 1 and idx == 0:
        return "de5"   # 结构助词补语标记
    return None


# ---- 连读变调（用户确认：TTS 严格按数字调读，需标注实际变调读音）----
# "一"的变调规则（只对单字成块生效；多字词由词表处理）：
#   后字去声(4) -> yí(yi2)   如 一个/一样/一件
#   后字非去声(1/2/3) -> yì(yi4)  如 一手/一天/一年
#   序数/词尾/句末 -> yī(yi1) 保持：第一/十一/初一/唯一/之一/万一/一一
# 例外判定：前字是序数标记(第初十廿卅百千万)且"一"是末位；或"一"后无读音(句尾)。
ORDINAL_PREV = set("第初十廿卅百千")
def decide_yi(i, chars, cur, py):
    if cur != "yi1":
        return None
    prev = chars[i-1] if i > 0 else ""
    # 序数：第一/第二…的第；初一的初；十一/廿一的十/廿（"一"作个位且在前字后）
    if prev in ORDINAL_PREV:
        return None
    # 找后字声调（py 数组，跳过非汉字空读音）
    nxt_tone = None
    for j in range(i+1, min(i+3, len(py))):
        if py[j] and len(py[j]) >= 4 and py[j][-1] in "12345":
            nxt_tone = py[j][-1]
            break
    if nxt_tone is None:
        return None              # 句尾/词尾，读本调 yi1
    if nxt_tone == "4":
        return "yi2"             # 去声前 -> yí
    return "yi4"                 # 阴平/阳平/上声前 -> yì

# "不"的变调：后字去声(4) -> bú(bu2)；其余 -> bù(bu4)。
# 数据：全书后字4声处已有 26350 个 bu2（词表变调），仍有 59022 个 bu4 未变 -> 统一。
def decide_bu(i, chars, cur, py):
    if cur not in ("bu4", "bu1"):
        return None
    nxt_tone = None
    for j in range(i+1, min(i+3, len(py))):
        if py[j] and len(py[j]) >= 4 and py[j][-1] in "12345":
            nxt_tone = py[j][-1]
            break
    if nxt_tone == "4":
        return "bu2"
    return None

# 卷：名词"卷册/画卷"读 juàn，动词"卷起/卷袖"读 juǎn。
# pypinyin 大词表把大量名词义标成 juǎn（173 juǎn vs 13 juàn）。
# 判据：后字是动词性搭配 -> juǎn；其余（含"画卷/万卷/密卷"等后接标点）-> juàn。
# "卷了卷X"重叠式的第二个卷（前字"了"且前前字"卷"）-> juǎn。
JUAN_VERB_NEXT = set("了起成着袖裤被铺饼刃好藏入回上到在出开拢紧曲缩")
def decide_juan(i, chars, cur, extra=None):
    nxt = chars[i+1] if i+1 < len(chars) else ""
    if nxt in JUAN_VERB_NEXT:
        return "juan3"
    # 重叠式"卷了卷X"：本字前字是"了"、再前是"卷" -> 动词 juǎn
    if i >= 2 and chars[i-1] == "了" and chars[i-2] == "卷":
        return "juan3"
    return "juan4"

def decide_chu(i, chars, cur, extra=None):
    """处 chǔ(动词:处置/处于) vs chù(名词:地方/处所)。
    大词表把名词义"一处/无处/用处/肩头处"等误标 chu3；这里只作用于单字块：
    动词义保留标志=前字 自/所/野(自处/所处/野处) 或 后字 世/之(处世事/处之)；
    其余 chu3 视为名词"地方/部位"义 -> chu4。"""
    if cur != "chu3":
        return None
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < len(chars) else ""
    if prev in "自所野" or nxt in "世之":
        return None
    return "chu4"

DECIDE = {
    "的": decide_de, "了": decide_le, "更": decide_geng,
    "曾": decide_zeng, "和": decide_he, "着": decide_zhe,
    "都": decide_dou, "只": decide_zhi,
    "与": decide_yu,
}
DECIDE_EXTRA = {"得": decide_de_modal, "卷": decide_juan, "处": decide_chu}
# 连读变调：签名 (i, chars, cur, py)，py 为整 run 读音数组
DECIDE_TONE = {"一": decide_yi, "不": decide_bu}

# ---- 教 jiào(教育/宗教/教训/使令) vs jiāo(传授知识技能) ----
# pypinyin 与大词表把传授义系统性误标 jiào：教过(148)/教你(191)/教我(123)/
# 教人做人/教拳(273)/教给/教出(86)/教得/教书。g2pM 同样全标 jiào，不可作判据。
# 判据：传授义后接受教对象/技能 -> jiāo；使令义"教人X(令人X)"、宗教/教育名词 -> jiào。
JIAO4_PREV = set("三两各儒道佛魔释立掌宗正回调身领请讨受赐")  # 三教/儒教/掌教/调教/请教/领教...
JIAO1_NEXT = set("我你他她别过给出得完书拳剑字画棋课唱做写读制手")  # 教我/教过/教给/教拳/教出/教得...
JIAO1_REN_NEXT2 = set("做习拳下向立安剑学识武艺技")  # 教人做人/习武/拳法/下棋/剑术...
JIAO1_HUI_NEXT2 = set("了徒弟我你他她人")  # 教会了X/教会徒弟 -> jiāo（教会学校/教会地 -> jiào）
JIAO1_BU_NEXT2 = set("了会动好出懂起")     # 教不会/教不动/教不好 -> jiāo（教不严 -> jiào）

def decide_jiao(i, chars):
    """返回 'jiao1' 表示此处的'教'是传授义；None 表示保持 jiào。"""
    n = len(chars)
    prev = chars[i-1] if i > 0 else ""
    nxt = chars[i+1] if i+1 < n else ""
    nxt2 = chars[i+2] if i+2 < n else ""
    nxt3 = chars[i+3] if i+3 < n else ""
    # 教一教X：两个"教"都读 jiāo（"一"的变调由 DECIDE_TONE 另算）
    if prev == "一" and i >= 2 and chars[i-2] == "教":
        return "jiao1"
    if nxt == "一" and nxt2 == "教":
        return "jiao1"
    # 宗教/教育/敬语前字 -> jiào（三教/儒教/道教/掌教/调教/请教/领教/受教...）
    if prev in JIAO4_PREV:
        return None
    if nxt == "人":
        # 使令义"教人X(令人伤心/觉得/失望)"读 jiào；仅传授义白名单读 jiāo
        if nxt2 in JIAO1_REN_NEXT2 or (nxt2 == "如" and nxt3 == "何"):
            return "jiao1"
        return None
    if nxt == "教":                       # 教教我：堆叠动词
        return "jiao1" if nxt2 in "我你他她人" else None  # 排除"三教教义/魔教教主"
    if nxt == "会":                       # 教会了X/教会徒弟 -> jiāo；教会学校 -> jiào
        return "jiao1" if nxt2 in JIAO1_HUI_NEXT2 else None
    if nxt == "不":                       # 教不会/教不动 -> jiāo；教不严 -> jiào
        if nxt2 == "严":
            return None
        return "jiao1" if nxt2 in JIAO1_BU_NEXT2 else None
    if nxt in JIAO1_NEXT:                 # 教我/教过/教给/教拳/教出/教得/教书...
        return "jiao1"
    return None
