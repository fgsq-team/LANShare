# GitHub Release 格式规定

仓库 `fgsq-team/LANShare`。端内「检查更新」直接消费这里的 tag、资产文件名和正文，格式不符会让更新检查失效。

## 1. 固定字段

| 字段 | 规定 | 示例 |
|---|---|---|
| Tag | `v<versionName>`，`v` 前缀；测试版版本名带 `_dev`，正式版不带 | `v1.3.6_dev` / `v1.4.0` |
| 标题 | `LANShare <versionName>`（不带 `v`） | `LANShare 1.4.0` |
| Prerelease | 版本名含 `_dev` 时**必须勾**；正式版**不勾**（自更新逻辑不看这个标志，勾不勾只影响网页端 `/releases/latest`） | `--prerelease` |
| 资产 | 一个 APK，`contentType` 为 `application/vnd.android.package-archive`，`label` 留空 | — |
| 正文 | Markdown，中文，见第 3 节模板 | — |

`versionName` 取自 `app/build.gradle` 的 `versionMajor/Minor/Patch`，与 `defaultConfig.versionName` 逐字一致。**tag 必须在版本号提交之后打**，否则出现 tag 写 1.3.6、包里是 1.3.5。

## 2. 资产文件名（硬规定）

```
LANShare_<versionName>_<versionCode>.apk
LANShare_1.4.0_126121801.apk
LANShare_1.3.6_dev_126121601.apk
```

`versionCode = 100000000 + YYMMDD*100 + 当日序号`，九位定长。

端内 `UpdateSource.parseApkVersionCode` 的解析规则：去掉 `.apk` → 取最后一个 `_` 之后的段 → **该段必须是 ≥6 位纯数字**，否则返回 -1，该发布被视为"没标版本号"，不参与新旧比对（状态 `ST_NO_CODE`）。此时端内只提示「已是最新版」，不弹更新窗——文件名不写版本号，等于这次发布对端内不可见。

由此推出三条禁令：

1. 文件名尾部不能出现非数字段（`LANShare_1.3.5_dev.apk` 这类旧命名尾段是 `dev`，已经比不出更新）。
2. 不能用 `versionName` 或发布时间代替 `versionCode` 判新旧。
3. 同日二次发布必须让 `versionBuild` +1，否则两个包同号。

## 3. 正文模板

```markdown
## 更新内容
- 一句话一条，动词开头，写用户能感知的变化
- 新功能与修复混排即可，重要项放前面

## 详细变更（可选）
### 投屏与控制
- 具体到模块的改动，句尾带 commit 短 hash 便于回溯（`8f284b5`）
```

- 分条用 `- `，一条一件事，不嵌套超过一层。
- 首屏可见的「更新内容」是用户在弹窗里真正会读的部分；「详细变更」给回溯用。
- 中英文之间留空格，标点用全角，与端内文案风格一致。

## 4. 端内 Markdown 的实际渲染限制

`UpdateDialog.markdown()` 是轻量转换（项目没有 markdown 渲染库），所以正文写法要落在它能保住的范围：

| 写法 | 端内结果 |
|---|---|
| `#`~`######` 标题 | 井号被删，文字保留，**没有字号层级** |
| `-` / `*` / `+` 列表 | 转成 `• ` |
| `**加粗**`、`*斜体*`、`` `行内代码` `` | 符号被剥掉，**重点和普通文字长得一样** |
| `[文字](链接)`、`![alt](图)` | 只剩「文字」/「alt」，**链接地址完全看不到** |
| ```` ``` 代码块 ```` | 围栏行被删，代码内容失去缩进 |
| 连续 3 个以上换行 | 压成 1 个空行 |

结论：想强调就单独成条或把词写在句子开头；需要用户访问的地址写完整明文（例：`https://github.com/fgsq-team/LANShare/releases`）；不用表格、任务列表、脚注、代码块。GitHub 网页端和端内弹窗是两套渲染，正文按"最朴素的分条列表"写，两边都不掉信息。

## 5. 创建命令

```bash
GH="/c/Program Files/GitHub CLI/gh.exe"
$GH release create v1.4.0 \
  app/build/outputs/apk/release/LANShare_1.4.0_126121801.apk \
  -R fgsq-team/LANShare --target main \
  --title "LANShare 1.4.0" --notes-file RELEASE_NOTES.md
```

测试版再加 `--prerelease`。写 `--target main` 把 tag 钉在主分支上，不依赖仓库默认分支的当前值。

上传后用 API 核对，别看仓库首页（prerelease 不算 latest，首页可能只显示 tag、看不到文件图标，这不等于失败）：

```bash
$GH release view v1.4.0 -R fgsq-team/LANShare --json isPrerelease,assets
```

`assets[].name` 要带 versionCode，`assets[].digest` 要等于本地 `sha256sum` 的值。

## 6. 接口侧约束

端内取的是 `GET /repos/fgsq-team/LANShare/releases?per_page=20`，自己扫所有非 draft 发布的资产挑最大 versionCode。**不能用 `/releases/latest`**——该接口排除 prerelease，只回最新正式版，测试版永远看不见，也就没法在 dev 通道上提示更新；1.4.0 起仓库里正式与测试两种发布并存，更要按 versionCode 自己比。匿名接口限流每小时 60 次，端内有对应的限流提示文案。
