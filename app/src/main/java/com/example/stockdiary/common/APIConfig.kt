package com.example.stockdiary.common

object APIEndpoints {
    // ===== 新浪财经 =====
    object Sina {
        const val BASE_URL = "https://finance.sina.com.cn"
        const val HQ_API = "https://hq.sinajs.cn"
        // 历史 K 线（HISTORY_API）与个股搜索（STOCK_SEARCH*）两组 endpoint 已随
        // getKLineData / searchStock 一起下线：App 的历史净值曲线走快照表、标的选择走
        // 导入与手动录入，两条链都没有产品调用方。常量表的价值是「当前在用的 endpoint
        // 全集」，混进已下线的会让下一个人以为它们还在用。
    }

    // ===== 东方财富 =====
    object Eastmoney {
        const val BASE_URL = "https://fundf10.eastmoney.com"
        /**
         * 天天基金移动端主机：基金前十大持仓明细走这里（纯 JSON、约 2KB/只）。
         * 与 F10 页面主机分开：`FundMNInverstPosition` 只在移动端域名提供。
         */
        const val MOBILE_BASE_URL = "https://fundmobapi.eastmoney.com"
        /** 基金持仓明细端点，拼在 [MOBILE_BASE_URL] 之后，FCODE=基金代码。 */
        const val FUND_HOLDINGS_PATH = "/FundMNewApi/FundMNInverstPosition"
        /**
         * 基金基本信息端点（移动端），拼在 [MOBILE_BASE_URL] 之后。
         *
         * 净值链路本来就请求它；`Datas.FTYPE`（如「指数型-海外股票」/「QDII-普通股票」）
         * 与 `Datas.INDEXCODE`（如 `NDX100` / `HSTECH`，无跟踪指数时为 `--`）是穿透层
         * 区分「指数/联接」「QDII 基金中基金」的依据（2026-12-20）。
         */
        const val FUND_BASIC_INFO_PATH = "/FundMNewApi/FundMNBasicInformation"
        /**
         * 基金资产配置端点（移动端），拼在 [MOBILE_BASE_URL] 之后。
         *
         * 返回近若干期的 `GP`（股票）/`ZQ`（债券）/`HB`（现金）/`QT`（其他）/`JJ`
         * （基金投资）占净值比，**都是百分数值**。联接基金只投目标 ETF 一只基金，
         * `JJ` 就是二次穿透需要的「持有目标 ETF 的比例」（实测 000961 = 90.23）。
         */
        const val FUND_ASSET_ALLOCATION_PATH = "/FundMNewApi/FundMNAssetAllocation"
        /**
         * 基金档案持仓端点（网页端），拼在 [BASE_URL] 之后。
         *
         * 参数：`type=jjcc`（股票）/ `type=zqcc`（债券）、`code`、`topline=10`、
         * `year`、`month`（3/6/9/12，对应季报 / 半年报 / 季报 / 年报）。
         * 只有 `month` 指定的那一期给全量或明细行，其它期一律只给前十大 ——
         * 所以「全量」必须按报告期逐个请求，不能指望一次拿全。
         *
         * 与移动端接口主机不同（这里要**桌面 UA**，移动端 UA 反而拿不到），
         * 详见 `FundHoldingAPI.fetchFromNetwork` 的说明。
         */
        const val FUND_ARCHIVES_PATH = "/FundArchivesDatas.aspx"
    }

    // ===== 币安 =====
    object Binance {
        /**
         * 签名账户接口（/account）专用主机：api.binance.com。
         * 账户查询需要 API Key + 签名，且只有 api.binance.com 提供 /account，
         * 公开行情镜像不服务该接口，所以**账户类请求必须留在这台主机**。
         */
        const val BASE_URL = "https://api.binance.com/api/v3"
        /**
         * 公开行情主机：data-api.binance.vision。
         *
         * 币安的**公开**行情镜像，与 api.binance.com 同套 /api/v3 路径、同返回结构，
         * 但**不做地区封锁**——api.binance.com 在部分地区直接回 451（Unavailable For
         * Legal Reasons），用户无论换几个出口 IP 都拿不到价（451 是「主机可达但被拒绝」，
         * 不是连不上，换 IP 无效）。
         *
         * 公开行情（ticker/24hr、ticker/price、klines）只读市场数据、无需密钥，一律走这个
         * 镜像，彻底绕开地区封锁。实测：api.binance.com/ticker/24hr 在本机网络返回 502/不可达，
         * 而 data-api.binance.vision/ticker/24hr?symbol=BTCUSDT 稳定返回 200 + lastPrice。
         */
        const val MARKET_DATA_BASE_URL = "https://data-api.binance.vision/api/v3"
        // TICKER 仍在使用（BinanceAccountAPI.PRICE_URL 拼它）；`EXCHANGE_INFO`（/exchangeInfo）
        // 与 `KLINE`（/klines）已零引用，随 BinanceAPI.getPrice/get24hrStats 与 klines
        // 链一起下线。取价统一走 UnifiedPriceService 的 /ticker/24hr 批量端点。
        const val TICKER = "/ticker/price"
    }

    // ===== 请求头 =====
    /**
     * 中证指数（阶段 3 的「指数权重对账」用，2026-12-19 实测可用）。
     *
     * 三个入口配合使用：基金档案页取「跟踪标的」中文名 → 指数搜索把名称换成指数代码 →
     * 权重 `.xls` 取全成分权重。权重文件是**低频**的（`closeweight/` 为固定路径、
     * 内容截至上月末；`closeweightlintiao/{yyyyMMdd}/` 只有最新一期，相邻日期会 404），
     * 所以只做对账、不参与主展示。
     */
    object Csindex {
        const val BASE_URL = "https://www.csindex.com.cn"

        /** 名称 → 指数代码（实测返回 `{"data":[{"indexCode":"000300","indexName":"沪深300"}]}`）。 */
        const val FUZZY_SEARCH_PATH = "/csindex-home/indexInfo/index-fuzzy-search"

        /**
         * 全成分权重 `.xls` 的固定路径前缀（拼 `{indexCode}closeweight.xls`）。
         *
         * 注意旧域名 `csi-web-dev.oss-cn-shanghai-finance-1-pub.aliyuncs.com` 已 403，
         * 只有 `oss-ch.csindex.com.cn` 可用；深证/国证系（399xxx）在这里是 404，
         * 所以阶段 3 只对中证系 A 股指数生效。
         */
        const val WEIGHT_BASE_URL =
            "https://oss-ch.csindex.com.cn/static/html/csindex/public/uploads/file/autofile/closeweight"

        /** 基金档案页（东方财富），取「跟踪标的」。 */
        const val FUND_PROFILE_PATH = "/jbgk_%s.html"
    }

    object Headers {
        const val SINA_REFERER = "https://finance.sina.com.cn"
        const val EASTMONEY_REFERER = "https://fundf10.eastmoney.com/"
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        /**
         * 天天基金**移动端**持仓接口（`FundMNInverstPosition`）专用 UA。
         *
         * 该接口只认移动端 UA：桌面 UA 会返回 `Success=false / ErrCode=61136403
         * （"网络繁忙"）`，静默拿不到任何持仓（2026-12-18 真机 109 只全挂实证）。
         * 不能改共用的 [USER_AGENT]——汇率等链路在用桌面 UA 且无此限制。
         */
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

        /**
         * 「极简」UA：只有产品名，无平台/浏览器信息。
         *
         * 使用源：BinanceAccountAPI、UnifiedPriceService、DataSourceHealthChecker
         * （健康探活）、EastmoneyDelistedQuoteApi、FundAPI（K 线/净值抓取）、
         * SinaFundDividendApiService。这些源只要求带 UA，不校验具体取值。
         */
        const val USER_AGENT_BARE = "Mozilla/5.0"

        /**
         * Chrome/120 桌面完整 UA（Windows NT 10.0; Win64; x64）。
         *
         * 使用源：EastmoneyDividendApiService（东财分红页）。注意与
         * [USER_AGENT] 的区别：本值带 `(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36`。
         */
        const val USER_AGENT_CHROME_120 =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /**
         * Chrome/123 桌面完整 UA（Windows NT 10.0; Win64; x64）。
         *
         * 使用源：TencentStockAPI（腾讯行情）。注意与 [USER_AGENT_CHROME_120]
         * 仅浏览器版本号不同（123.0.0.0 vs 120.0.0.0），不可互换。
         */
        const val USER_AGENT_CHROME_123 =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36"

        /**
         * 桌面短 UA（Windows NT 10.0; Win64; x64，无浏览器后缀）即 [USER_AGENT]。
         *
         * 使用源：DividendService、EastmoneyFundDividendAnnualApiService、
         * FundDividendApiService、FuyaoDividendApiService、SinaStockAPI。
         */
    }
}

object Timeouts {
    const val CONNECT_MS = 10000
    const val READ_MS = 15000
    const val WRITE_MS = 15000
    /**
     * 单次调用的墙钟硬上限（[okhttp3.OkHttpClient.Builder.callTimeout]）。
     *
     * connect/read 超时只约束「单个连接上的单次 IO」，而 OkHttp 默认
     * `retryOnConnectionFailure(true)`：主机解析出多个 IP（币安常同时给 IPv6/IPv4 一串）
     * 时会逐个地址重试，每个地址各自重新计 connecting 超时，叠加起来单个 call
     * 能挂近一小时——实测 LDLTCUSDT 挂了 3478 秒，把 AssetSyncManager 的并发
     * 信号量整个堵死，一轮同步跑到 70 分钟。
     *
     * callTimeout 覆盖从 enqueue 到响应读完的**整段**时间，包括重试与排队，
     * 是「主机压根不可达」的底层兜底。
     *
     * 2027-01-02 调整：从 20000 → 35000，**必须比 [REQUEST_HARD_DEADLINE_MS] 大**。
     * 旧值 20s 会比协程层 30s 硬截止先触发，导致真机日志永远看不到「硬截止触发」，
     * 既无法核验硬截止是否生效，又让业务层的重试（如基金档案两个候选）各吃一个 20s、
     * 叠加成 40.9s。现在单次请求统一在 30s 由 OkHttpCallExt 墙钟触发并落明确 WARN，
     * callTimeout 35s 仅作为取消后线程仍未收尾的最终保险。
     */
    const val CALL_MS = 35000

    /**
     * 单个可取消网络请求（及共享预算业务阶段）的墙钟硬上限（协程 `withTimeout` 层）。
     *
     * 比 [CALL_MS] 小：正常情况下由它先在 30s 触发、记录「请求硬截止触发」WARN 并
     * `Call.cancel()` 中断底层 IO；callTimeout 只兜它覆盖不到/取消后仍未返回的极端情况。
     * 全部 API 请求点都已统一走 OkHttpCallExt 的硬截止封装，不会再有无可中断的阻塞 execute 残留。
     */
    const val REQUEST_HARD_DEADLINE_MS = 30000L
}

object CacheConfig {
    /**
     * 汇率刷新 TTL：6 小时。App 启动与币安导入都会触发刷新，
     * 靠它避免短时间内重复回源；离线时沿用当前汇率，不阻塞任何链路。
     */
    const val EXCHANGE_RATE_TTL_MS = 6 * 60 * 60 * 1000L

    /**
     * 基金前十大持仓的**内存缓存** TTL：6 小时。
     *
     * 前十大持仓来自季报，一个季度才更新一次；TTL 只需挡住「同一页面反复进出」
     * 的无谓请求，没必要按净值那种分钟级口径走。
     *
     * 档案债券表（zqcc）前十大与报告期缺失时的债券兜底仍走这个 6 小时值；正常移动端
     * 前十大已放宽为 `FundHoldingTtlPolicy.MOBILE_TOP10_TTL_MS`（7 天），因档案 514 限流
     * 回落的前十大是临时产物，由 `THROTTLED_TTL_MS` 按 3 小时判且不落盘为可用快照
     * （2026-12-20 / 2026-12-22）。档案全量 / 季报的可复用窗口见下面的披露期口径。
     */
    const val FUND_HOLDING_TTL_MS = 6 * 60 * 60 * 1000L

    /**
     * 网页端档案接口「半年报 / 年报全量持仓」在**报告期缺失 / 脏数据**时的兜底 TTL：7 天。
     *
     * 正常全量 / 季报快照不按这两个常量走：有效期由 `FundHoldingTtlPolicy` 按披露期判
     * （抓取起最长 30 天，且不晚于下一披露截止日）。这里只给老快照 / 报告期不可解析的
     * 脏数据兜底，避免它们无限期有效或每次进页面都重抓。
     */
    const val FUND_ARCHIVE_FULL_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * 网页端档案接口「季报明细」在**报告期缺失 / 脏数据**时的兜底 TTL：1 天。
     *
     * 正常季报同样走 `FundHoldingTtlPolicy` 的披露期口径（最长 30 天 + 下一披露截止日）；
     * 1 天仅用于解析不出报告期的兜底，不会让刚出的季报被缓存 7 天锁死。
     */
    const val FUND_ARCHIVE_QUARTER_TTL_MS = 24 * 60 * 60 * 1000L
}

object RequestLimits {
    const val MAX_RETRY = 3
    const val BATCH_SIZE = 20
    const val DELAY_MS = 300L
}
