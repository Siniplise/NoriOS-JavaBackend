package net.siniplise.noriosbackend.arcade.cartridge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 我画你猜（pictionary）的**服务端权威状态机**（本地模式用）。
 *
 * <h2>真值来源（不是猜的）</h2>
 * <ol>
 *   <li>{@code golden/20261030-174825/ws.jsonl}：Python 后端（响应头 `server: uvicorn`）的真实帧。
 *       挂载 state、startSession/startNextRound/submitGuess/skipRound 的 cmd、
 *       runtime_transition 的完整 patches/events 都在里面（v1–v14）。</li>
 *   <li>上游前端 bundle {@code frontend/assets/GameScreen-*.js} 的 reducer（{@code Xo} 表）：
 *       拒绝文案、settings 合并顺序、超时结算、判定函数都按那份源码抄；
 *       词库（zh/en 各 345 条，本类内嵌的是过滤掉 {@code removed} 后的 325 条）也来自同一份 bundle。</li>
 * </ol>
 *
 * <h2>state 形状（golden 实测，别改键名）</h2>
 * <pre>
 * settings:  { sessionDurationMs, inferenceMode, locale }
 * gameState: null = 未开局；开局后：
 *   {
 *     phase: "PLAYING" | "RESULTS",
 *     score: { solved, skipped },
 *     round: {
 *       roundId: "round_&lt;atMs&gt;_&lt;base36×6&gt;", startedAtMs, word, drawingId,
 *       pinyin: [[声母, 韵母] × n]（en 词库没有拼音，字段省略）,
 *       synonyms: [...],
 *       roles: { drawer, guesser }, status: "active"|"solved"|"skipped"|"unfinished",
 *       noriRedrawEpoch: 0,
 *       guesses: ["…"]（Q90，服务端独有：本轮猜过的词，对齐旧 Node p.guesses）,
 *       lastGuess?: { by, text, atMs, correct }, solvedAtMs?
 *     },
 *     history: [ { word, drawingId, roles, elapsedMs, outcome } ]
 *   }
 * </pre>
 * ★ 顶层键是 {@code gameState}（和 chess/codenames 一样），**不是** {@code game}（那是 cakeduel 的）。
 * ★ {@code round.synonyms} 与 {@code history[].drawingId} 是**服务端独有**的字段（前端 reducer 不写），
 * 但 golden 里有，所以照抄：判定与"换轮避让"都要用。
 *
 * <h2>patches 粒度</h2>
 * {@link JsonDiffs} 只做顶层 diff，所以每条 transition 的 patch 都是
 * {@code /gameState} 整块 replace（startSession 改 settings 时再加一条 {@code /settings}）——
 * 与 golden 一致，不是"整块替换 state"。
 *
 * <h2>已知与前端/旧实现的差异（写清楚，别当成已支持）</h2>
 * <ul>
 *   <li><b>繁转简</b>：前端用 OpenCC（{@code Po}）把繁体输入转简体后再判定；Java 侧没有这份表，
 *       只做全角→半角 + 去标点。繁体猜测会判错，属于已知缺口。</li>
 *   <li><b>{@code yn("played")}</b>：前端超时/强制结束时除了 {@code session_finished} 还会发一条
 *       桌面 facts 事件；golden 里没有任何结束时序，本类只发 {@code session_finished}。</li>
 *   <li><b>她的猜测</b>：服务端没有视觉模型，{@link #agentCommand} 在她是猜者时返回 {@code null}，
 *       等前端/大脑走 dispatch 发 {@code submitGuess}（golden 里那两条"问号/棒棒糖"就是这么来的）。</li>
 * </ul>
 */
public final class PictionaryEngine implements CartridgeEngine {

    static final String CARTRIDGE_ID = "pictionary";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // ── 协议常量 ──────────────────────────────────────────────

    static final String ROLE_PLAYER = "player";
    static final String ROLE_AGENT = "agent";

    static final String PHASE_PLAYING = "PLAYING";
    static final String PHASE_RESULTS = "RESULTS";

    static final String ROUND_ACTIVE = "active";
    static final String ROUND_SOLVED = "solved";
    static final String ROUND_SKIPPED = "skipped";
    static final String ROUND_UNFINISHED = "unfinished";

    static final String LOCALE_ZH = "zh-CN";
    static final String LOCALE_EN = "en";

    static final long DEFAULT_SESSION_DURATION_MS = 180_000L;
    static final String DEFAULT_INFERENCE_MODE = "fast";
    static final String DEFAULT_LOCALE = LOCALE_ZH;

    /** 前端 {@code He} 在 zh-CN 下去掉的标点（连中文标点一起，照抄 bundle 的字符类）。 */
    private static final String ZH_PUNCT =
            "[\"#$%&'()*+,\\-./:;<=>?@\\[\\\\\\]^_`{|}~。，！？、；：\"\"''（）【】《》]";

    private static final char[] BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz".toCharArray();

    // ── 词库（来自 frontend/assets/GameScreen-*.js 的 Do/Lo，已过滤 removed） ──
    //
    // 编码：每条一行
    //   zh: word|synonym1,synonym2|drawingId|声母,韵母;声母,韵母
    //   en: drawingId|synonym1,synonym2      （英文的 word 恒等于 drawingId，见 bundle）
    // 拼音里的 "-" 表示 null（零声母，前端数据里就是 null）。

    private static final String ZH_WORDS = """
            航空母舰|航母|aircraft carrier|h,ang;k,ong;m,u;j,ian
            飞机|飞行器|airplane|f,ei;j,i
            闹钟|闹表|alarm clock|n,ao;zh,ong
            救护车||ambulance|j,iu;h,u;ch,e
            天使||angel|t,ian;sh,i
            蚂蚁||ant|m,a;y,i
            铁砧|砧子|anvil|t,ie;zh,en
            苹果||apple|p,ing;g,uo
            手臂|胳膊,臂|arm|sh,ou;b,i
            斧头|斧子|axe|f,u;t,ou
            背包|双肩包|backpack|b,ei;b,ao
            香蕉||banana|x,iang;j,iao
            绷带|纱布|bandage|b,eng;d,ai
            谷仓|仓库|barn|g,u;c,ang
            棒球||baseball|b,ang;q,iu
            棒球棒|球棒|baseball bat|b,ang;q,iu;b,ang
            篮子|筐|basket|l,an;z,i
            篮球||basketball|l,an;q,iu
            蝙蝠||bat|b,ian;f,u
            浴缸|浴盆|bathtub|y,u;g,ang
            海滩|沙滩|beach|h,ai;t,an
            熊||bear|x,iong
            胡须|胡子|beard|h,u;x,u
            床||bed|ch,uang
            蜜蜂||bee|m,i;f,eng
            腰带|皮带|belt|y,ao;d,ai
            长凳|板凳|bench|ch,ang;d,eng
            自行车|单车,脚踏车|bicycle|z,i;x,ing;ch,e
            望远镜||binoculars|w,ang;y,uan;j,ing
            鸟||bird|n,iao
            生日蛋糕|生日蛋糕|birthday cake|sh,eng;r,i;d,an;g,ao
            黑莓||blackberry|h,ei;m,ei
            蓝莓||blueberry|l,an;m,ei
            书|书籍|book|sh,u
            回旋镖|回力镖|boomerang|h,ui;x,uan;b,iao
            瓶盖||bottlecap|p,ing;g,ai
            领结|蝴蝶结|bowtie|l,ing;j,ie
            手镯|手环|bracelet|sh,ou;zh,uo
            大脑|脑|brain|d,a;n,ao
            面包||bread|m,ian;b,ao
            桥||bridge|q,iao
            西兰花|花椰菜|broccoli|x,i;l,an;h,ua
            扫帚|扫把|broom|s,ao;zh,ou
            水桶|桶|bucket|sh,ui;t,ong
            推土机||bulldozer|t,ui;t,u;j,i
            公共汽车|公交车,巴士|bus|g,ong;g,ong;q,i;ch,e
            灌木|树丛,草丛|bush|g,uan;m,u
            蝴蝶||butterfly|h,u;d,ie
            仙人掌||cactus|x,ian;r,en;zh,ang
            蛋糕|糕点|cake|d,an;g,ao
            计算器|计算器|calculator|j,i;s,uan;q,i
            日历|月历|calendar|r,i;l,i
            骆驼||camel|l,uo;t,uo
            相机|照相机,摄像机|camera|x,iang;j,i
            篝火|营火|campfire|g,ou;h,uo
            蜡烛||candle|l,a;zh,u
            大炮|加农炮|cannon|d,a;p,ao
            汽车|小汽车,轿车|car|q,i;ch,e
            胡萝卜||carrot|h,u;l,uo;b,o
            城堡||castle|ch,eng;b,ao
            猫||cat|m,ao
            吊扇|风扇|ceiling fan|d,iao;sh,an
            大提琴||cello|d,a;t,i;q,in
            手机|移动电话,电话|cell phone|sh,ou;j,i
            椅子||chair|y,i;z,i
            教堂||church|j,iao;t,ang
            圆形|圆圈,圈|circle|y,uan;x,ing
            时钟|钟表|clock|sh,i;zh,ong
            云|云朵|cloud|y,un
            咖啡杯||coffee cup|k,a;f,ei;b,ei
            指南针|罗盘|compass|zh,i;n,an;zh,en
            电脑|计算机|computer|d,ian;n,ao
            饼干|曲奇|cookie|b,ing;g,an
            沙发||couch|sh,a;f,a
            牛||cow|n,iu
            螃蟹||crab|p,ang;x,ie
            蜡笔|彩色笔|crayon|l,a;b,i
            鳄鱼||crocodile|-,e;y,u
            王冠|皇冠|crown|w,ang;g,uan
            游轮|邮轮|cruise ship|y,ou;l,un
            杯子|茶杯|cup|b,ei;z,i
            钻石||diamond|z,uan;sh,i
            狗||dog|g,ou
            海豚||dolphin|h,ai;t,un
            甜甜圈|多纳圈|donut|t,ian;t,ian;q,uan
            门||door|m,en
            龙||dragon|l,ong
            梳妆台|衣柜,柜子|dresser|sh,u;zh,uang;t,ai
            钻头|电钻|drill|z,uan;t,ou
            鼓||drums|g,u
            鸭子||duck|y,a;z,i
            哑铃||dumbbell|y,a;l,ing
            耳朵|耳|ear|-,er;d,uo
            肘部|手肘|elbow|zh,ou;b,u
            大象||elephant|d,a;x,iang
            信封||envelope|x,in;f,eng
            橡皮擦|橡皮|eraser|x,iang;p,i;c,a
            眼睛|眼|eye|y,an;j,ing
            眼镜||eyeglasses|y,an;j,ing
            脸|面部|face|l,ian
            风扇|电扇|fan|f,eng;sh,an
            羽毛||feather|y,u;m,ao
            栅栏|围栏|fence|zh,a;l,an
            手指|指头|finger|sh,ou;zh,i
            消防栓|消火栓|fire hydrant|x,iao;f,ang;sh,uan
            壁炉|火炉|fireplace|b,i;l,u
            消防车||firetruck|x,iao;f,ang;ch,e
            鱼||fish|y,u
            火烈鸟|红鹤|flamingo|h,uo;l,ie;n,iao
            手电筒|电筒|flashlight|sh,ou;d,ian;t,ong
            人字拖|拖鞋|flip flops|r,en;z,i;t,uo
            落地灯|台灯|floor lamp|l,uo;d,i;d,eng
            花|花朵,鲜花|flower|h,ua
            飞碟|UFO|flying saucer|f,ei;d,ie
            脚|足|foot|j,iao
            叉子|餐叉|fork|ch,a;z,i
            青蛙||frog|q,ing;w,a
            平底锅|煎锅|frying pan|p,ing;d,i;g,uo
            花园|庭院|garden|h,ua;y,uan
            长颈鹿||giraffe|ch,ang;j,ing;l,u
            山羊胡|小胡子|goatee|sh,an;y,ang;h,u
            高尔夫球杆|球杆|golf club|g,ao;-,er;f,u;q,iu;g,an
            葡萄||grapes|p,u;t,ao
            草|青草|grass|c,ao
            吉他||guitar|j,i;t,a
            汉堡包|汉堡|hamburger|h,an;b,ao;b,ao
            锤子|铁锤|hammer|ch,ui;z,i
            手||hand|sh,ou
            竖琴||harp|sh,u;q,in
            帽子||hat|m,ao;z,i
            耳机|头戴式耳机|headphones|-,er;j,i
            刺猬||hedgehog|c,i;w,ei
            直升机|直升飞机|helicopter|zh,i;sh,eng;j,i
            头盔|安全帽|helmet|t,ou;k,ui
            六边形|六角形|hexagon|l,iu;b,ian;x,ing
            马||horse|m,a
            医院||hospital|y,i;y,uan
            热气球||hot air balloon|r,e;q,i;q,iu
            热狗||hot dog|r,e;g,ou
            浴缸|按摩浴缸,热水浴缸|hot tub|y,u;g,ang
            沙漏||hourglass|sh,a;l,ou
            房子|房屋|house|f,ang;z,i
            盆栽|室内植物|house plant|p,en;z,ai
            飓风|台风|hurricane|j,u;f,eng
            冰淇淋|冰激凌|ice cream|b,ing;q,i;l,in
            夹克|外套|jacket|j,ia;k,e
            监狱|牢房|jail|j,ian;y,u
            袋鼠||kangaroo|d,ai;sh,u
            钥匙||key|y,ao;sh,i
            键盘||keyboard|j,ian;p,an
            膝盖|膝|knee|x,i;g,ai
            刀|刀子|knife|d,ao
            梯子||ladder|t,i;z,i
            灯笼||lantern|d,eng;l,ong
            笔记本电脑|笔记本|laptop|b,i;j,i;b,en;d,ian;n,ao
            叶子|树叶|leaf|y,e;z,i
            腿||leg|t,ui
            灯泡|电灯泡|light bulb|d,eng;p,ao
            打火机||lighter|d,a;h,uo;j,i
            灯塔||lighthouse|d,eng;t,a
            闪电||lightning|sh,an;d,ian
            线|线条|line|x,ian
            狮子||lion|sh,i;z,i
            口红|唇膏|lipstick|k,ou;h,ong
            龙虾||lobster|l,ong;x,ia
            棒棒糖||lollipop|b,ang;b,ang;t,ang
            邮箱|信箱|mailbox|y,ou;x,iang
            地图||map|d,i;t,u
            火柴||matches|h,uo;ch,ai
            喇叭|扩音器|megaphone|l,a;b,a
            美人鱼||mermaid|m,ei;r,en;y,u
            麦克风|话筒|microphone|m,ai;k,e;f,eng
            微波炉||microwave|w,ei;b,o;l,u
            猴子||monkey|h,ou;z,i
            月亮|月球|moon|y,ue;l,iang
            蚊子||mosquito|w,en;z,i
            摩托车|摩托|motorbike|m,o;t,uo;ch,e
            山|山峰|mountain|sh,an
            老鼠|鼠|mouse|l,ao;sh,u
            小胡子|八字胡|moustache|x,iao;h,u;z,i
            嘴|嘴巴|mouth|z,ui
            马克杯|杯子|mug|m,a;k,e;b,ei
            蘑菇||mushroom|m,o;g,u
            钉子||nail|d,ing;z,i
            项链||necklace|x,iang;l,ian
            鼻子|鼻|nose|b,i;z,i
            海洋|大海|ocean|h,ai;y,ang
            八边形|八角形|octagon|b,a;b,ian;x,ing
            章鱼||octopus|zh,ang;y,u
            洋葱||onion|y,ang;c,ong
            烤箱|烤炉|oven|k,ao;x,iang
            猫头鹰|枭|owl|m,ao;t,ou;y,ing
            画笔|画刷|paintbrush|h,ua;b,i
            油漆桶|颜料桶|paint can|y,ou;q,i;t,ong
            棕榈树|椰子树|palm tree|z,ong;l,ü;sh,u
            熊猫||panda|x,iong;m,ao
            裤子|长裤|pants|k,u;z,i
            回形针|曲别针|paper clip|h,ui;x,ing;zh,en
            降落伞||parachute|j,iang;l,uo;s,an
            鹦鹉||parrot|y,ing;w,u
            护照||passport|h,u;zh,ao
            花生||peanut|h,ua;sh,eng
            梨||pear|l,i
            豌豆||peas|w,an;d,ou
            铅笔||pencil|q,ian;b,i
            企鹅||penguin|q,i;-,e
            钢琴||piano|g,ang;q,in
            相框|画框|picture frame|x,iang;k,uang
            猪||pig|zh,u
            枕头||pillow|zh,en;t,ou
            菠萝|凤梨|pineapple|b,o;l,uo
            披萨|比萨饼|pizza|p,i;s,a
            钳子|老虎钳|pliers|q,ian;z,i
            警车||police car|j,ing;ch,e
            池塘|池子|pond|ch,i;t,ang
            游泳池|泳池|pool|y,ou;y,ong;ch,i
            冰棒|冰棍|popsicle|b,ing;b,ang
            明信片||postcard|m,ing;x,in;p,ian
            土豆|马铃薯|potato|t,u;d,ou
            电源插座|插座|power outlet|d,ian;y,uan;ch,a;z,uo
            钱包|手提包|purse|q,ian;b,ao
            兔子||rabbit|t,u;z,i
            浣熊||raccoon|h,uan;x,iong
            收音机|无线电|radio|sh,ou;y,in;j,i
            雨||rain|y,u
            彩虹||rainbow|c,ai;h,ong
            耙子||rake|p,a;z,i
            遥控器||remote control|y,ao;k,ong;q,i
            犀牛||rhinoceros|x,i;n,iu
            步枪|来复枪|rifle|b,u;q,iang
            河|河流|river|h,e
            过山车|云霄飞车|roller coaster|g,uo;sh,an;ch,e
            轮滑鞋|旱冰鞋|rollerskates|l,un;h,ua;x,ie
            帆船||sailboat|f,an;ch,uan
            三明治|三文治|sandwich|s,an;m,ing;zh,i
            锯子|锯|saw|j,u;z,i
            萨克斯管|萨克斯|saxophone|s,a;k,e;s,i;g,uan
            剪刀||scissors|j,ian;d,ao
            蝎子||scorpion|x,ie;z,i
            螺丝刀|改锥|screwdriver|l,uo;s,i;d,ao
            海龟||sea turtle|h,ai;g,ui
            跷跷板||see saw|q,iao;q,iao;b,an
            鲨鱼||shark|sh,a;y,u
            羊|绵羊|sheep|y,ang
            鞋|鞋子|shoe|x,ie
            短裤||shorts|d,uan;k,u
            铲子|铁锹|shovel|ch,an;z,i
            水槽|洗手池|sink|sh,ui;c,ao
            滑板||skateboard|h,ua;b,an
            头骨|骷髅|skull|t,ou;g,u
            摩天大楼|高楼|skyscraper|m,o;t,ian;d,a;l,ou
            笑脸|笑脸|smiley face|x,iao;l,ian
            蜗牛||snail|w,o;n,iu
            蛇||snake|sh,e
            雪花||snowflake|x,ue;h,ua
            雪人||snowman|x,ue;r,en
            足球||soccer ball|z,u;q,iu
            袜子||sock|w,a;z,i
            蜘蛛||spider|zh,i;zh,u
            勺子|汤匙|spoon|sh,ao;z,i
            电子表格|表格|spreadsheet|d,ian;z,i;b,iao;g,e
            正方形|方形|square|zh,eng;f,ang;x,ing
            波浪线|曲线|squiggle|b,o;l,ang;x,ian
            松鼠||squirrel|s,ong;sh,u
            楼梯|阶梯|stairs|l,ou;t,i
            星星|星|star|x,ing;x,ing
            牛排||steak|n,iu;p,ai
            立体声音响|音响|stereo|l,i;t,i;sh,eng;y,in;x,iang
            听诊器||stethoscope|t,ing;zh,en;q,i
            缝线|针脚|stitches|f,eng;x,ian
            停止标志|停车标志|stop sign|t,ing;zh,i;b,iao;zh,i
            炉子|火炉|stove|l,u;z,i
            草莓||strawberry|c,ao;m,ei
            路灯|街灯|streetlight|l,u;d,eng
            潜艇|潜水艇|submarine|q,ian;t,ing
            行李箱|手提箱|suitcase|x,ing;l,i;x,iang
            太阳|日|sun|t,ai;y,ang
            天鹅||swan|t,ian;-,e
            毛衣|针织衫|sweater|m,ao;y,i
            秋千|荡秋千|swing set|q,iu;q,ian
            剑||sword|j,ian
            注射器|针管,针筒|syringe|zh,u;sh,e;q,i
            桌子|台子|table|zh,uo;z,i
            茶壶||teapot|ch,a;h,u
            泰迪熊|玩具熊,小熊,熊|teddy-bear|t,ai;d,i;x,iong
            电话||telephone|d,ian;h,ua
            电视|电视机|television|d,ian;sh,i
            网球拍|球拍|tennis racquet|w,ang;q,iu;p,ai
            帐篷||tent|zh,ang;p,eng
            埃菲尔铁塔||The Eiffel Tower|-,ai;f,ei;-,er;t,ie;t,a
            长城|万里长城|The Great Wall of China|ch,ang;ch,eng
            蒙娜丽莎||The Mona Lisa|m,eng;n,a;l,i;sh,a
            老虎|虎|tiger|l,ao;h,u
            烤面包机|吐司机|toaster|k,ao;m,ian;b,ao;j,i
            脚趾|趾|toe|j,iao;zh,i
            马桶|厕所|toilet|m,a;t,ong
            牙齿|牙|tooth|y,a;ch,i
            牙刷||toothbrush|y,a;sh,ua
            牙膏||toothpaste|y,a;g,ao
            龙卷风|旋风|tornado|l,ong;j,uan;f,eng
            拖拉机||tractor|t,uo;l,a;j,i
            红绿灯|交通灯|traffic light|h,ong;l,ü;d,eng
            火车||train|h,uo;ch,e
            树||tree|sh,u
            三角形||triangle|s,an;j,iao;x,ing
            长号||trombone|ch,ang;h,ao
            卡车|货车|truck|k,a;ch,e
            小号|喇叭|trumpet|x,iao;h,ao
            T恤|短袖衫|t-shirt|t,i;x,u
            雨伞|伞|umbrella|y,u;s,an
            内衣|内裤|underwear|n,ei;y,i
            面包车|厢式货车|van|m,ian;b,ao;ch,e
            花瓶||vase|h,ua;p,ing
            小提琴||violin|x,iao;t,i;q,in
            洗衣机||washing machine|x,i;y,i;j,i
            西瓜||watermelon|x,i;g,ua
            水滑梯||waterslide|sh,ui;h,ua;t,i
            鲸鱼||whale|j,ing;y,u
            轮子|车轮|wheel|l,un;z,i
            风车||windmill|f,eng;ch,e
            酒瓶||wine bottle|j,iu;p,ing
            酒杯|高脚杯|wine glass|j,iu;b,ei
            手表||wristwatch|sh,ou;b,iao
            瑜伽||yoga|y,u;j,ia
            斑马||zebra|b,an;m,a
            """;

    private static final String EN_WORDS = """
            aircraft carrier|
            airplane|plane,aircraft
            alarm clock|alarm,clock
            ambulance|
            angel|
            ant|
            anvil|
            apple|
            arm|
            axe|ax
            backpack|rucksack,pack
            banana|
            bandage|
            barn|
            baseball|
            baseball bat|bat
            basket|
            basketball|
            bat|
            bathtub|tub,bath
            beach|
            bear|
            beard|
            bed|
            bee|
            belt|
            bench|
            bicycle|bike,cycle
            binoculars|binocs
            bird|
            birthday cake|cake
            blackberry|
            blueberry|
            book|
            boomerang|
            bottlecap|bottle cap
            bowtie|bow tie
            bracelet|
            brain|
            bread|
            bridge|
            broccoli|
            broom|
            bucket|pail
            bulldozer|
            bus|
            bush|shrub
            butterfly|
            cactus|
            cake|
            calculator|
            calendar|
            camel|
            camera|
            campfire|camp fire,fire
            candle|
            cannon|
            car|automobile,vehicle
            carrot|
            castle|
            cat|kitty,kitten
            ceiling fan|fan
            cello|violoncello
            cell phone|cellphone,mobile,mobile phone,smartphone,phone
            chair|
            church|
            circle|
            clock|
            cloud|
            coffee cup|coffee,cup
            compass|
            computer|pc,desktop
            cookie|biscuit
            couch|sofa
            cow|
            crab|
            crayon|
            crocodile|croc
            crown|
            cruise ship|cruise,ship
            cup|
            diamond|
            dog|puppy,pup
            dolphin|
            donut|doughnut
            door|
            dragon|
            dresser|chest of drawers,drawers
            drill|
            drums|drum set,drumkit
            duck|
            dumbbell|weight
            ear|
            elbow|
            elephant|
            envelope|
            eraser|rubber
            eye|
            eyeglasses|glasses,spectacles
            face|
            fan|
            feather|
            fence|
            finger|
            fire hydrant|hydrant,fireplug
            fireplace|
            firetruck|fire truck,fire engine
            fish|
            flamingo|
            flashlight|torch
            flip flops|sandals,thongs
            floor lamp|lamp
            flower|
            flying saucer|ufo,unidentified flying object
            foot|
            fork|
            frog|
            frying pan|frypan,skillet
            garden|
            giraffe|
            goatee|
            golf club|club
            grapes|
            grass|
            guitar|
            hamburger|burger
            hammer|
            hand|
            harp|
            hat|cap
            headphones|earphones,earbuds
            hedgehog|
            helicopter|chopper,copter
            helmet|
            hexagon|
            horse|
            hospital|
            hot air balloon|balloon
            hot dog|hotdog
            hot tub|jacuzzi,spa
            hourglass|sand timer
            house|home
            house plant|houseplant,plant
            hurricane|
            ice cream|icecream
            jacket|coat
            jail|prison
            kangaroo|
            key|
            keyboard|
            knee|
            knife|
            ladder|
            lantern|
            laptop|notebook
            leaf|
            leg|
            light bulb|bulb,light
            lighter|
            lighthouse|
            lightning|
            line|
            lion|
            lipstick|
            lobster|
            lollipop|lolly,sucker
            mailbox|post box,letter box
            map|
            matches|matchsticks
            megaphone|
            mermaid|
            microphone|mic,mike
            microwave|microwave oven
            monkey|
            moon|
            mosquito|
            motorbike|motorcycle
            mountain|
            mouse|
            moustache|mustache
            mouth|
            mug|
            mushroom|
            nail|
            necklace|
            nose|
            ocean|sea
            octagon|
            octopus|
            onion|
            oven|
            owl|
            paintbrush|brush,paint brush
            paint can|paint canister,paint tin
            palm tree|palm
            panda|
            pants|trousers
            paper clip|paperclip
            parachute|
            parrot|
            passport|
            peanut|
            pear|
            peas|
            pencil|
            penguin|
            piano|
            picture frame|frame
            pig|hog
            pillow|
            pineapple|
            pizza|
            pliers|
            police car|police,cop car
            pond|
            pool|swimming pool
            popsicle|ice pop,ice lolly
            postcard|
            potato|
            power outlet|outlet,socket,power socket
            purse|handbag
            rabbit|bunny
            raccoon|
            radio|
            rain|
            rainbow|
            rake|
            remote control|remote
            rhinoceros|rhino
            rifle|
            river|
            roller coaster|coaster
            rollerskates|roller skates,skates
            sailboat|sail boat,sailing boat
            sandwich|sandwich
            saw|
            saxophone|sax
            scissors|
            scorpion|
            screwdriver|
            sea turtle|turtle
            see saw|seesaw,teeter totter
            shark|
            sheep|
            shoe|
            shorts|
            shovel|
            sink|
            skateboard|skate board
            skull|
            skyscraper|
            smiley face|smiley,smile
            snail|
            snake|
            snowflake|
            snowman|
            soccer ball|football
            sock|
            spider|
            spoon|
            spreadsheet|
            square|
            squiggle|
            squirrel|
            stairs|steps,staircase
            star|
            steak|
            stereo|
            stethoscope|
            stitches|
            stop sign|stop
            stove|cooker
            strawberry|
            streetlight|street light,street lamp
            submarine|sub
            suitcase|luggage
            sun|
            swan|
            sweater|jumper
            swing set|swings,swing
            sword|
            syringe|
            table|
            teapot|tea pot
            teddy-bear|teddy bear,teddy,bear
            telephone|phone
            television|tv,telly
            tennis racquet|tennis racket,racket
            tent|
            The Eiffel Tower|eiffel tower
            The Great Wall of China|great wall,great wall of china
            The Mona Lisa|mona lisa
            tiger|
            toaster|
            toe|
            toilet|loo,bathroom
            tooth|
            toothbrush|
            toothpaste|
            tornado|
            tractor|
            traffic light|traffic lights,stoplight
            train|
            tree|
            triangle|
            trombone|
            truck|
            trumpet|
            t-shirt|tee,tshirt,t shirt
            umbrella|
            underwear|
            van|
            vase|
            violin|fiddle
            washing machine|washer
            watermelon|
            waterslide|water slide
            whale|
            wheel|
            windmill|
            wine bottle|bottle
            wine glass|glass
            wristwatch|watch
            yoga|
            zebra|
            """;

    private static final List<Word> ZH_POOL = parseZh(ZH_WORDS);
    private static final List<Word> EN_POOL = parseEn(EN_WORDS);

    // ── 依赖 ──────────────────────────────────────────────────

    /** cmd 缺 {@code atMs} 时的时间源。生产用墙钟，测试可注入。 */
    private final LongSupplier clock;
    /** 选词与 roundId 后缀的随机源。生产用 {@link Random}，测试可注入种子。 */
    private final Random random;

    public PictionaryEngine() {
        this(System::currentTimeMillis, new Random());
    }

    PictionaryEngine(LongSupplier clock, Random random) {
        this.clock = clock;
        this.random = random;
    }

    @Override
    public String cartridgeId() {
        return CARTRIDGE_ID;
    }

    /**
     * 与 {@code LocalArcadeWebSocket.pictionaryIdle()} 完全一致：
     * {@code settings} 三键 + {@code gameState:null}（前端 StartScreen 靠 null 停在开始屏）。
     */
    @Override
    public ObjectNode initialState() {
        ObjectNode state = MAPPER.createObjectNode();
        ObjectNode settings = state.putObject("settings");
        settings.put("sessionDurationMs", DEFAULT_SESSION_DURATION_MS);
        settings.put("inferenceMode", DEFAULT_INFERENCE_MODE);
        settings.put("locale", DEFAULT_LOCALE);
        state.putNull("gameState");
        return state;
    }

    @Override
    public ApplyResult reduce(JsonNode stateNode, String actor, JsonNode cmd) {
        if (stateNode == null || !stateNode.isObject()) {
            throw new CommandRejected("state must be an object");
        }
        if (!ROLE_PLAYER.equals(actor) && !ROLE_AGENT.equals(actor)) {
            throw new CommandRejected("Unknown actor: " + actor);
        }
        String type = text(cmd, "type");
        if (type == null || type.isBlank()) {
            throw new CommandRejected("cmd.type is required");
        }
        ObjectNode state = (ObjectNode) stateNode.deepCopy();
        ArrayNode events = MAPPER.createArrayNode();
        ObjectNode result = switch (type) {
            case "startSession" -> startSession(state, cmd, events);
            case "startNextRound" -> startNextRound(state, cmd, events);
            case "submitGuess" -> submitGuess(state, actor, cmd, events);
            case "skipRound" -> skipRound(state, actor, cmd, events);
            case "noriRedraw" -> noriRedraw(state, actor, events);
            case "submitStrokeBatch" -> submitStrokeBatch(state, actor);
            case "forceEndSession" -> forceEndSession(state, cmd, events);
            default -> throw new CommandRejected("Unknown Pictionary command: " + type);
        };
        return new ApplyResult(state, result, events);
    }

    /**
     * 她是猜者时**不替她猜**：服务端没有视觉模型，猜词由前端/大脑发 {@code submitGuess}。
     *
     * <p>注意 {@code LocalArcadeWebSocket.runAgentTurns} 对 {@code null} 的处理是"立刻收手"，
     * 所以这里返回 null 不会造成空转。
     */
    @Override
    public JsonNode agentCommand(JsonNode state) {
        return null;
    }

    @Override
    public JsonNode recoveryCommand(JsonNode state) {
        return null;
    }

    /** 0 = 玩家（该猜），1 = 她（该猜），-1 = 没人该动。 */
    @Override
    public int actingIndex(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || !PHASE_PLAYING.equals(text(game, "phase"))) {
            return -1;
        }
        JsonNode round = game.get("round");
        if (round == null || !round.isObject() || !ROUND_ACTIVE.equals(text(round, "status"))) {
            return -1;
        }
        return ROLE_AGENT.equals(text(round.path("roles"), "guesser")) ? 1 : 0;
    }

    // ── 指令实现 ──────────────────────────────────────────────

    private ObjectNode startSession(ObjectNode state, JsonNode cmd, ArrayNode events) {
        ObjectNode current = gameOf(state);
        if (current != null && PHASE_PLAYING.equals(text(current, "phase"))) {
            throw new CommandRejected("Session already in progress");
        }
        long atMs = atMs(cmd);
        ObjectNode settings = mergeSettings(state, cmd);
        state.set("settings", settings);
        String locale = localeOf(settings);

        Word word = pickWord(locale, Set.of());
        ObjectNode roles = roles(ROLE_PLAYER);
        String roundId = newRoundId(atMs);
        ObjectNode round = newRound(word, roundId, atMs, roles);

        ObjectNode game = MAPPER.createObjectNode();
        game.put("phase", PHASE_PLAYING);
        ObjectNode score = game.putObject("score");
        score.put("solved", 0);
        score.put("skipped", 0);
        game.set("round", round);
        game.putArray("history");
        state.set("gameState", game);

        events.add(event("session_started"));
        events.add(roundStartedEvent(round));

        ObjectNode result = success();
        result.put("roundId", roundId);
        return result;
    }

    private ObjectNode startNextRound(ObjectNode state, JsonNode cmd, ArrayNode events) {
        ObjectNode game = requirePlaying(state, "Session is not active");
        JsonNode round = game.get("round");
        if (round == null || !round.isObject()) {
            throw new CommandRejected("Session is not active");
        }
        if (ROUND_ACTIVE.equals(text(round, "status"))) {
            throw new CommandRejected("Round is still active");
        }
        long atMs = atMs(cmd);
        ObjectNode roles = swapRoles(round.get("roles"));
        String locale = localeOf(state.path("settings"));

        Set<String> avoid = new LinkedHashSet<>();
        String currentId = text(round, "drawingId");
        if (currentId != null) {
            avoid.add(currentId.toLowerCase(Locale.ROOT));
        }
        for (JsonNode entry : game.path("history")) {
            String used = textOrNull(entry.get("drawingId"));
            if (used != null) {
                avoid.add(used.toLowerCase(Locale.ROOT));
            }
        }

        Word word = pickWord(locale, avoid);
        String roundId = newRoundId(atMs);
        game.set("round", newRound(word, roundId, atMs, roles));

        events.add(roundStartedEvent((ObjectNode) game.get("round")));
        ObjectNode result = success();
        result.put("roundId", roundId);
        return result;
    }

    private ObjectNode submitGuess(ObjectNode state, String actor, JsonNode cmd, ArrayNode events) {
        ObjectNode game = requirePlaying(state, "Session is not active");
        JsonNode round = game.get("round");
        if (round == null || !round.isObject() || !ROUND_ACTIVE.equals(text(round, "status"))) {
            throw new CommandRejected("Round is not active");
        }
        ObjectNode roundNode = (ObjectNode) round;
        if (!actor.equals(text(round.path("roles"), "guesser"))) {
            throw new CommandRejected("Not the current guesser");
        }
        String rawText = text(cmd, "text");
        String guess = rawText == null ? "" : rawText.trim();
        if (guess.isEmpty()) {
            throw new CommandRejected("Empty guess");
        }
        long atMs = atMs(cmd);
        String locale = localeOf(state.path("settings"));
        Word entry = findWord(locale, text(round, "drawingId"), text(round, "word"));
        boolean correct = matches(guess, entry, locale);

        // Q90：本轮猜过的词记进 round.guesses（对齐旧 Node 的 p.guesses）——
        // 观察里会带「别再猜这些」，回合循环也会据此拦掉重复猜测。
        recordGuess(roundNode, guess);

        ObjectNode lastGuess = roundNode.putObject("lastGuess");
        lastGuess.put("by", actor);
        lastGuess.put("text", guess);
        lastGuess.put("atMs", atMs);
        lastGuess.put("correct", correct);

        ObjectNode submitted = event("guess_submitted");
        submitted.put("roundId", text(round, "roundId"));
        submitted.put("by", actor);
        submitted.put("text", guess);
        submitted.put("correct", correct);
        events.add(submitted);

        ObjectNode result = success();
        result.put("correct", correct);
        if (!correct) {
            return result;
        }

        long startedAtMs = round.path("startedAtMs").asLong(atMs);
        long elapsedMs = Math.max(0L, atMs - startedAtMs);
        appendHistory(game, round, elapsedMs, ROUND_SOLVED);
        ObjectNode score = scoreOf(game);
        score.put("solved", score.path("solved").asInt(0) + 1);
        roundNode.put("status", ROUND_SOLVED);
        roundNode.put("solvedAtMs", atMs);

        ObjectNode solved = event("round_solved");
        solved.put("roundId", text(round, "roundId"));
        solved.put("by", actor);
        solved.put("word", text(round, "word"));
        solved.put("elapsedMs", elapsedMs);
        events.add(solved);

        maybeFinish(state, game, events);
        return result;
    }

    /**
     * 把一次猜测记进 {@code round.guesses}（Q90，对齐旧 Node {@code p.guesses}）。
     * 同一轮里同一个词只记一次；正确的那次也记（记录发生在判定之后、结算之前）。
     */
    private static void recordGuess(ObjectNode round, String guess) {
        ArrayNode guesses = round.get("guesses") instanceof ArrayNode existing
                ? existing
                : round.putArray("guesses");
        for (JsonNode g : guesses) {
            if (g != null && g.isString() && guess.equals(g.asString().trim())) {
                return;
            }
        }
        guesses.add(guess);
    }

    /**
     * 这个词本轮是不是已经猜过（Q90）。旧 Node 的 picTick 在发命令前会
     * {@code if ((p.guesses || []).includes(guess)) return;}，避免同一幅画反复猜同一个错词。
     */
    public static boolean isDuplicateGuess(JsonNode state, String guess) {
        ObjectNode game = gameOf(state);
        String trimmed = guess == null ? "" : guess.trim();
        if (game == null || trimmed.isEmpty()) {
            return false;
        }
        JsonNode round = game.get("round");
        JsonNode guesses = (round != null && round.isObject()) ? round.get("guesses") : null;
        if (guesses == null || !guesses.isArray()) {
            return false;
        }
        for (JsonNode g : guesses) {
            if (g != null && g.isString() && trimmed.equals(g.asString().trim())) {
                return true;
            }
        }
        return false;
    }

    private ObjectNode skipRound(ObjectNode state, String actor, JsonNode cmd, ArrayNode events) {
        ObjectNode game = requirePlaying(state, "Session is not active");
        JsonNode round = game.get("round");
        if (round == null || !round.isObject() || !ROUND_ACTIVE.equals(text(round, "status"))) {
            throw new CommandRejected("Round is not active");
        }
        JsonNode roles = round.path("roles");
        boolean participant = actor.equals(text(roles, "drawer")) || actor.equals(text(roles, "guesser"));
        if (!participant) {
            throw new CommandRejected("Not allowed to skip this round");
        }
        long atMs = atMs(cmd);
        long startedAtMs = round.path("startedAtMs").asLong(atMs);
        long elapsedMs = Math.max(0L, atMs - startedAtMs);

        appendHistory(game, round, elapsedMs, ROUND_SKIPPED);
        ObjectNode score = scoreOf(game);
        score.put("skipped", score.path("skipped").asInt(0) + 1);
        ((ObjectNode) round).put("status", ROUND_SKIPPED);

        ObjectNode skipped = event("round_skipped");
        skipped.put("roundId", text(round, "roundId"));
        skipped.put("by", actor);
        events.add(skipped);

        maybeFinish(state, game, events);
        return success();
    }

    private ObjectNode noriRedraw(ObjectNode state, String actor, ArrayNode events) {
        if (!ROLE_AGENT.equals(actor)) {
            throw new CommandRejected("Only Nori can redraw");
        }
        ObjectNode game = requirePlaying(state, "Session is not active");
        JsonNode round = game.get("round");
        if (round == null || !round.isObject() || !ROUND_ACTIVE.equals(text(round, "status"))) {
            throw new CommandRejected("Round is not active");
        }
        if (!ROLE_AGENT.equals(text(round.path("roles"), "drawer"))) {
            throw new CommandRejected("Nori is not the drawer");
        }
        int epoch = round.path("noriRedrawEpoch").asInt(0) + 1;
        ((ObjectNode) round).put("noriRedrawEpoch", epoch);

        ObjectNode redraw = event("nori_redraw");
        redraw.put("roundId", text(round, "roundId"));
        redraw.put("epoch", epoch);
        events.add(redraw);

        ObjectNode result = MAPPER.createObjectNode();
        result.put("epoch", epoch);
        return result;
    }

    /**
     * 笔画只是"她看图"的输入，服务端 state 里没有画布（{@code game/pictionary/PictionaryBoard}
     * 是给 driver 攒图的旁路）。所以这里 state 不变、events 为空 ⇒ 运行时回
     * {@code committed:false}，与 golden 里那 12 条 submitStrokeBatch 的 ack 完全一致。
     *
     * <p>Q74 提醒：玩家是画者时，笔画批<b>不会</b>进 transition，因此 {@code runAgentTurns}
     * 不会被它触发；「她该猜了」也不是引擎自己会推进的事（{@link #agentCommand} /
     * {@link #recoveryCommand} 在这里故意给 null）。上游 Node 是靠事件通道驱动的：
     * 前端每笔画发 {@code pictionary.revision}，服务端回 {@code pictionary.snapshot.request}
     * 拿图后再开她的回合。这条链路在 LocalArcadeWebSocket 的 handleEvent 里还缺着——
     * 别把"她不动"当成引擎 bug 去改这里的 committed 语义（会跟前端 reducer 对不上）。
     */
    private ObjectNode submitStrokeBatch(ObjectNode state, String actor) {
        if (!ROLE_PLAYER.equals(actor)) {
            throw new CommandRejected("Only player can submit strokes");
        }
        ObjectNode game = requirePlaying(state, "Session is not active");
        JsonNode round = game.get("round");
        if (round == null || !round.isObject() || !ROUND_ACTIVE.equals(text(round, "status"))) {
            throw new CommandRejected("Round is not active");
        }
        if (!ROLE_PLAYER.equals(text(round.path("roles"), "drawer"))) {
            throw new CommandRejected("Player is not the drawer");
        }
        return success();
    }

    private ObjectNode forceEndSession(ObjectNode state, JsonNode cmd, ArrayNode events) {
        ObjectNode game = gameOf(state);
        if (game == null || !PHASE_PLAYING.equals(text(game, "phase"))) {
            ObjectNode refused = MAPPER.createObjectNode();
            refused.put("success", false);
            return refused;
        }
        long atMs = atMs(cmd);
        JsonNode round = game.get("round");
        long startedAtMs = round == null ? atMs : round.path("startedAtMs").asLong(atMs);
        long elapsedMs = Math.max(0L, atMs - startedAtMs);
        if (round != null && round.isObject()) {
            appendHistory(game, round, elapsedMs, ROUND_UNFINISHED);
            ((ObjectNode) round).put("status", ROUND_UNFINISHED);
        }
        game.put("phase", PHASE_RESULTS);
        events.add(event("session_finished"));
        return success();
    }

    // ── 规则细节 ──────────────────────────────────────────────

    /**
     * 前端 {@code tn}：会话累计时长（history 里 elapsedMs 之和）到点就转 RESULTS 并发
     * {@code session_finished}。golden 里没有这个时序，按前端源码实现。
     */
    private static void maybeFinish(ObjectNode state, ObjectNode game, ArrayNode events) {
        if (!PHASE_PLAYING.equals(text(game, "phase"))) {
            return;
        }
        long duration = state.path("settings").path("sessionDurationMs").asLong(DEFAULT_SESSION_DURATION_MS);
        if (duration <= 0) {
            return;
        }
        long total = 0;
        for (JsonNode entry : game.path("history")) {
            total += entry.path("elapsedMs").asLong(0);
        }
        if (total < duration) {
            return;
        }
        game.put("phase", PHASE_RESULTS);
        events.add(event("session_finished"));
    }

    /**
     * 选词：对齐前端 {@code sn} —— 过滤掉 avoid（小写 drawingId），全被排除时退回整池。
     */
    private Word pickWord(String locale, Set<String> avoid) {
        List<Word> pool = poolFor(locale);
        List<Word> available = new ArrayList<>();
        for (Word word : pool) {
            if (!avoid.contains(word.drawingId().toLowerCase(Locale.ROOT))) {
                available.add(word);
            }
        }
        if (available.isEmpty()) {
            available = pool;
        }
        return available.get(random.nextInt(available.size()));
    }

    /** 判定：对齐前端 {@code xn}（zh 是**子串包含**，en 是词边界包含 + 去空格包含）。 */
    static boolean matches(String guess, Word entry, String locale) {
        String normalized = normalize(guess, locale);
        if (LOCALE_ZH.equals(locale)) {
            if (entry.word() != null && !entry.word().isEmpty() && normalized.contains(entry.word())) {
                return true;
            }
            for (String synonym : entry.synonyms()) {
                if (!synonym.isEmpty() && normalized.contains(synonym)) {
                    return true;
                }
            }
            return false;
        }
        String wrapped = " " + normalized + " ";
        String answer = normalize(entry.word(), locale);
        if (!answer.isEmpty() && wrapped.contains(" " + answer + " ")) {
            return true;
        }
        for (String synonym : entry.synonyms()) {
            String candidate = normalize(synonym, locale);
            if (!candidate.isEmpty() && wrapped.contains(" " + candidate + " ")) {
                return true;
            }
        }
        String flatGuess = normalized.replace(" ", "");
        String flatAnswer = answer.replace(" ", "");
        return !flatAnswer.isEmpty() && flatGuess.contains(flatAnswer);
    }

    /**
     * 对齐前端 {@code He}/{@code Be}：trim → 压空白 → 全角转半角 →
     * （zh）去标点 /（en）NFKD 去重音 + 非字母数字换空格 + 小写 + 去开头 the|a|an。
     *
     * <p>★ zh 的繁转简（前端 {@code Po}）没有等价实现，见类注释的"已知差异"。
     */
    static String normalize(String text, String locale) {
        if (text == null) {
            return "";
        }
        String s = text.trim().replaceAll("\\s+", " ");
        StringBuilder half = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            half.append(c >= '\uff01' && c <= '\uff5e' ? (char) (c - 0xfee0) : c);
        }
        s = half.toString();
        if (LOCALE_ZH.equals(locale)) {
            return s.replaceAll(ZH_PUNCT, "");
        }
        s = Normalizer.normalize(s, Normalizer.Form.NFKD);
        s = s.replaceAll("\\p{M}+", "");
        s = s.toLowerCase(Locale.ROOT);
        s = s.replaceAll("[^a-z0-9\\s]", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s.replaceAll("^(?:the|a|an)\\s+", "");
    }

    // ── state 工具 ────────────────────────────────────────────

    /** 前端 {@code Bo}：第一位画者恒为玩家。 */
    private static ObjectNode roles(String drawer) {
        ObjectNode roles = MAPPER.createObjectNode();
        roles.put("drawer", drawer);
        roles.put("guesser", ROLE_PLAYER.equals(drawer) ? ROLE_AGENT : ROLE_PLAYER);
        return roles;
    }

    /** 前端 {@code Uo}：drawer/guesser 互换。 */
    private static ObjectNode swapRoles(JsonNode previous) {
        String drawer = text(previous, "drawer");
        return roles(ROLE_PLAYER.equals(drawer) ? ROLE_AGENT : ROLE_PLAYER);
    }

    private static ObjectNode newRound(Word word, String roundId, long atMs, ObjectNode roleNode) {
        ObjectNode round = MAPPER.createObjectNode();
        round.put("roundId", roundId);
        round.put("startedAtMs", atMs);
        round.put("word", word.word());
        round.put("drawingId", word.drawingId());
        if (word.pinyin() != null) {
            round.set("pinyin", word.pinyin().deepCopy());
        }
        round.set("synonyms", strings(word.synonyms()));
        round.set("roles", roleNode);
        round.put("status", ROUND_ACTIVE);
        round.put("noriRedrawEpoch", 0);
        round.set("guesses", MAPPER.createArrayNode());
        return round;
    }

    private static ObjectNode roundStartedEvent(ObjectNode round) {
        ObjectNode event = event("round_started");
        event.put("roundId", text(round, "roundId"));
        event.set("roles", round.get("roles").deepCopy());
        event.put("drawingId", text(round, "drawingId"));
        return event;
    }

    private static ObjectNode event(String type) {
        ObjectNode event = MAPPER.createObjectNode();
        event.put("type", type);
        return event;
    }

    private static ObjectNode success() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("success", true);
        return result;
    }

    private static void appendHistory(ObjectNode game, JsonNode round, long elapsedMs, String outcome) {
        ArrayNode history = game.get("history") instanceof ArrayNode existing
                ? existing
                : game.putArray("history");
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("word", text(round, "word"));
        String drawingId = text(round, "drawingId");
        if (drawingId != null) {
            entry.put("drawingId", drawingId);
        }
        entry.set("roles", round.path("roles").deepCopy());
        entry.put("elapsedMs", elapsedMs);
        entry.put("outcome", outcome);
        history.add(entry);
    }

    private static ObjectNode scoreOf(ObjectNode game) {
        JsonNode score = game.get("score");
        return score != null && score.isObject() ? (ObjectNode) score : game.putObject("score");
    }

    private ObjectNode mergeSettings(ObjectNode state, JsonNode cmd) {
        ObjectNode merged = MAPPER.createObjectNode();
        merged.put("sessionDurationMs", DEFAULT_SESSION_DURATION_MS);
        merged.put("inferenceMode", DEFAULT_INFERENCE_MODE);
        merged.put("locale", DEFAULT_LOCALE);
        overlay(merged, state.get("settings"));
        overlay(merged, cmd.get("settings"));
        return merged;
    }

    private static void overlay(ObjectNode target, JsonNode source) {
        if (source == null || !source.isObject()) {
            return;
        }
        JsonNode duration = source.get("sessionDurationMs");
        if (duration != null && duration.isNumber()) {
            target.put("sessionDurationMs", duration.asLong());
        }
        JsonNode mode = source.get("inferenceMode");
        if (mode != null && mode.isString() && !mode.asString().isBlank()) {
            target.put("inferenceMode", mode.asString());
        }
        JsonNode locale = source.get("locale");
        if (locale != null && locale.isString() && !locale.asString().isBlank()) {
            target.put("locale", locale.asString());
        }
    }

    private static ObjectNode requirePlaying(ObjectNode state, String message) {
        ObjectNode game = gameOf(state);
        if (game == null || !PHASE_PLAYING.equals(text(game, "phase"))) {
            throw new CommandRejected(message);
        }
        return game;
    }

    /**
     * 安全取 {@code gameState}：Jackson 的 {@code get()} 在字段为 JSON null 时返回
     * {@link tools.jackson.databind.node.NullNode}（不是 Java null），直接强转会抛
     * {@code ClassCastException} —— 未开局时正是这种情况（chess 那边踩过同样的坑）。
     */
    private static ObjectNode gameOf(JsonNode state) {
        if (state == null) {
            return null;
        }
        JsonNode game = state.get("gameState");
        return game != null && game.isObject() ? (ObjectNode) game : null;
    }

    private String newRoundId(long atMs) {
        StringBuilder suffix = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            suffix.append(BASE36[random.nextInt(BASE36.length)]);
        }
        return "round_" + atMs + "_" + suffix;
    }

    private long atMs(JsonNode cmd) {
        if (cmd != null) {
            JsonNode at = cmd.get("atMs");
            if (at != null && at.isNumber() && at.asLong() > 0) {
                return at.asLong();
            }
        }
        return clock.getAsLong();
    }

    private static String localeOf(JsonNode settings) {
        String locale = text(settings, "locale");
        return LOCALE_EN.equals(locale) ? LOCALE_EN : LOCALE_ZH;
    }

    // ── 词库 ──────────────────────────────────────────────────

    /** 一条词库记录。{@code pinyin} 可能为 null（英文词库没有拼音）。 */
    record Word(String word, List<String> synonyms, String drawingId, ArrayNode pinyin) {
    }

    static List<Word> poolFor(String locale) {
        return LOCALE_EN.equals(locale) ? EN_POOL : ZH_POOL;
    }

    /** 测试用：词库条数（应与 bundle 里非 removed 的条数一致）。 */
    static int poolSize(String locale) {
        return poolFor(locale).size();
    }

    /**
     * 按 drawingId 查词（前端 `Te(locale).find(i => i.drawingId === round.drawingId)`）；
     * 查不到就退回 round 自己的 word，synonyms 为空。
     */
    private static Word findWord(String locale, String drawingId, String word) {
        if (drawingId != null) {
            for (Word candidate : poolFor(locale)) {
                if (candidate.drawingId().equalsIgnoreCase(drawingId)) {
                    return candidate;
                }
            }
        }
        return new Word(word == null ? "" : word, List.of(), drawingId == null ? "" : drawingId, null);
    }

    private static List<Word> parseZh(String raw) {
        List<Word> words = new ArrayList<>();
        raw.lines().forEach(line -> {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                return;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length < 4) {
                return;
            }
            words.add(new Word(parts[0].strip(), synonyms(parts[1]), parts[2].strip(), pinyin(parts[3].strip())));
        });
        return List.copyOf(words);
    }

    private static List<Word> parseEn(String raw) {
        List<Word> words = new ArrayList<>();
        raw.lines().forEach(line -> {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                return;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length < 2) {
                return;
            }
            String drawingId = parts[0].strip();
            words.add(new Word(drawingId, synonyms(parts[1]), drawingId, null));
        });
        return List.copyOf(words);
    }

    private static List<String> synonyms(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (String part : encoded.split(",")) {
            String synonym = part.strip();
            if (!synonym.isEmpty()) {
                list.add(synonym);
            }
        }
        return List.copyOf(list);
    }

    private static ArrayNode pinyin(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        ArrayNode syllables = MAPPER.createArrayNode();
        for (String syllable : encoded.split(";")) {
            String[] pair = syllable.split(",", -1);
            ArrayNode node = MAPPER.createArrayNode();
            addSyllable(node, pair.length > 0 ? pair[0] : null);
            addSyllable(node, pair.length > 1 ? pair[1] : null);
            syllables.add(node);
        }
        return syllables;
    }

    private static void addSyllable(ArrayNode node, String syllable) {
        if (syllable == null || syllable.isBlank() || "-".equals(syllable)) {
            node.addNull();
        } else {
            node.add(syllable);
        }
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode array = MAPPER.createArrayNode();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    // ── 小工具 ────────────────────────────────────────────────

    private static String text(JsonNode node, String field) {
        return node == null ? null : textOrNull(node.get(field));
    }

    private static String textOrNull(JsonNode value) {
        if (value == null || value.isNull() || value.isContainer()) {
            return null;
        }
        return value.asString();
    }
}
