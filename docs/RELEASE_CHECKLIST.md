# 发版前检查清单（Release Checklist）

> ⚠️ **历史归档（2026-11-15 标注）**：本文写于 **2026-11-06**，流程思路仍有参考价值，但文中门禁步数、测试数量、APK 命名等具体数字已演进，**不代表当前基线**。
> 现行门禁 `tools/check_gate.sh` 为 **9 步**（8 个 `run_step` + `verify_test_count`），基线 **1701 例 / 155 XML / 0 失败**；出包约定见项目记忆 `D:\主人的任务\.workbuddy\memory\MEMORY.md`（只出 arm64-v8a、release unsigned 后用 `apksigner.bat` 手动签名）。
> **当前明确不出包**（梦瑶 2026-11-15 指示「不用出包」）；若她改主意，再按 `docs/HANDOFF.md` 文末补记与最新 `git log` 执行本清单。

> **为什么需要这份清单**：`tools/check_gate.sh` 与 `.github/workflows/gate.yml` 都是**无设备**的
> 静态 / JVM 校验：它们能编译 androidTest 源码、能离线比对迁移 SQL 与 schema JSON，
> 但**执行不了** instrumentation 测试，也**验不了** release 混淆后的真实行为。
> Room v18 迁移的 `IdentityHash` 运行时校验尤其如此——离线 Python 脚本替代不了。
> 所以发版前必须由人在**真机或模拟器**上补跑一次并留档。
> `check_gate.sh` 末尾只打印一行提醒、不自动执行本清单（避免拖慢日常门禁）。

每次发版（打 release 包 / 推 `main`）前，按顺序完成三项，逐项把命令输出留档。

---

## ① 质量门禁全绿

```bash
bash tools/check_gate.sh
```

必须打印 `GATE PASSED`，且 `verify_test_count` 一行里的失败 / 错误均为 0。

这一步包含：2 步毫秒级源码不变量静态检查（含校验器自身的负向反证）、
`compileDebugKotlin`、`compileDebugAndroidTestKotlin`、离线迁移校验（含 17→18 列断言）、
迁移数据保留校验、全量 JVM 单测。
**不要带 `--skip-unit-test`**：那个开关只是改文档 / 改脚本时的本地快速通道，发版不适用。

---

## ② 真机 / 模拟器跑 instrumentation 测试并留档输出 —— **本步需要设备**

```bash
# Windows
./gradlew.bat connectedDebugAndroidTest
# macOS / Linux
./gradlew connectedDebugAndroidTest
```

⚠️ **必须先接上真机或启动模拟器**（`adb devices` 能看到设备），否则任务会失败。

**为什么这一步不可省**：这是 Room v18 迁移 `IdentityHash` 的**唯一端到端验证**。
老用户跨 v1→v18 升级时，Room 打开真实数据库会校验 IdentityHash；若某条手写迁移
与导出的 `18.json` 不一致，会直接抛 `IllegalStateException` —— 用户**一开 App 就崩、
无法自愈、只能卸载重装 = 丢全部资产数据**。

- `tools/validate_migration.py` 是**离线**脚本：它按 JSON 建 in-memory 库、执行迁移 SQL、
  用 PRAGMA 双向比对，验的是「SQL 跑完的 schema」，**不会触发 Room 的 IdentityHash 校验**，
  因此替代不了第 ② 步。
- `check_gate.sh` 只做 `compileDebugAndroidTestKotlin`（编译，不执行），
  `MigrationTest.kt` 真跑起来要靠本步。
- CI（`.github/workflows/gate.yml`）跑在 `ubuntu-latest`、无设备、不配 emulator，
  **跑不了** `connectedAndroidTest`，只能靠人工这一遍。

把完整输出留档（例如 `docs/release-evidence/<日期>-connectedAndroidTest.log`），
发版记录里注明设备型号 / API 级别与执行结果。

### ②-b 交割单导入的行级原子性（2026-11-24 新增，**必须有设备，单测覆盖不到**）

> **设备要求：API 29+**（项目 `minSdk = 29`）。API 26–28 的 `DatabaseUtils` 把
> `ROLLBACK … TO` 误判成 `STATEMENT_ABORT` 并直接结束事务（SQL 不下发），行级原子性
> 不成立——Android 8.0–9.0 已明确不再支持，不要用这些版本做本项验证。

导入一份**故意含坏行**的交割单（建议：3 行，第 2 行数量填 `-1` 或超长非法文本），
然后核对两件事：

1. **持仓数量** = 第 1、3 行之和（**不含**第 2 行）；
2. **交易流水**恰好 2 笔，且与第 1、3 行对应。

两者都要对，不能只看一个：只看流水会漏掉「持仓改了流水没写」，只看持仓会漏掉反向。

**为什么单测替代不了**：`BrokerageImportService.commit` 用 SQLite savepoint 做行级边界，
而 JVM 单测里 `SupportSQLiteDatabase` 是 mock —— 没有连接、没有 session，真正的
`ROLLBACK TO` 由 SQLite 引擎执行这件事**没有被验证**。单测钉住的是「指令发得对、成对、
名字唯一、语义解释正确」（`BrokerageImportServiceTest` 的
`commit 流水写成功后持仓写入失败_*` / `commit 持仓写入已落地后报错_*`，两条都做过变异验证：
注释掉生产侧 savepoint 必红）；**钉不住**「SQLite 真的把那一行退回去了」。
若这一步失败，说明 savepoint 没打到同一个连接上，行级原子性不成立——那时应退回
「先写流水、后改持仓」的单向顺序（只保证不出现「持仓改了流水没写」）。

---

## ③ release 包构建 + 签名 + 安装冒烟

```bash
# 只打 arm64-v8a（真机常用 ABI，体积约 31MB；不传该参数则出四 ABI 通用包）
./gradlew.bat assembleRelease -PabiFilter=arm64-v8a

# 用正式 keystore 签名并校验签名
apksigner sign --ks <你的 keystore> --ks-key-alias <别名> \
    --out GoldVault-release-signed.apk \
    app/build/outputs/apk/release/app-release-unsigned.apk
apksigner verify --verbose GoldVault-release-signed.apk

# 装到真机做冒烟
adb install -r GoldVault-release-signed.apk
```

冒烟至少覆盖：冷启动不崩、首页能出数、下拉刷新能跑完、从旧版本覆盖安装后资产数据仍在。

**为什么 release 必须单独验**：`release` 开了 `isMinifyEnabled` / `isShrinkResources`，
Gson / Room / Compose 在混淆后的行为与 debug 不同；`proguard-rules.pro` 的 `-keep` 规则
目前是刻意保留的（改动必须真机验证，收益不抵风险），但「规则没改」不等于「包没问题」，
所以每次发版仍要装一遍真机。

---

## 留档模板

| 项 | 命令 | 结果 | 输出位置 |
|---|---|---|---|
| ① 门禁 | `bash tools/check_gate.sh` | `GATE PASSED` / 失败数 0 | |
| ② 设备测试 | `connectedDebugAndroidTest` | PASS / 设备 / API | |
| ③ release | `assembleRelease` + `apksigner` + `adb install -r` | 冒烟结论 | |
