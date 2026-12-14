# 在线补丁源：怎么让 Manager 自己拉更新

这个 fork 里加了两个东西：

- `.github/workflows/local-proxy-release.yml`：每天合并一次上游 `MorpheApp/morphe-patches` 的 `main`，构建带内置代理的补丁包，发布到固定 Release `lp-latest`，并把 `patches-bundle.json` 写回仓库。
- `.github/scripts/make_local_proxy_bundle.py`：生成 Manager 认的清单文件，并用固定的 Ed25519 密钥给 mpp 签名、验证。

## 在 Manager 里怎么加

来源 → **+** → **源 URL** 填：

```
github.com/ZhaQi2020/morphe-patches
```

一次只能填一条，粘完点**添加**。填完 Manager 会自己去读 `main` 分支的 `patches-bundle.json`，之后点源卡片上的**更新**按钮，或者等它自己检查，就能拿到新版本。

也可以直接填清单的直链，效果一样但不会跟着分支走：

```
https://raw.githubusercontent.com/ZhaQi2020/morphe-patches/main/patches-bundle.json
```

## 更新是怎么发生的

```
上游 main 有新提交
      ↓  每天 03:10（也可以手动点 Actions → Run workflow）
workflow 里 git merge upstream/main
      ↓
构建 patches-<版本>.mpp
      ↓
发布到 Release lp-latest（附件每次覆盖）
      ↓
patches-bundle.json 写回 main，version 形如 2.5.137
      ↓
Manager 读到新 version，提示更新
```

版本号规则是**上游版本 + 构建序号**：上游 `2.5.0`，第 137 次构建就是 `2.5.137`。这样不管上游有没有升版本号，这里的版本都只增不减，Manager 才认得出「有新版本」。上游哪天升到 `2.6.0`，这里自动变成 `2.6.<序号>`，仍然更大。

## 上游改动把我们改崩了怎么办

`git merge` 冲突时 workflow **不会失败退出**，而是 `git merge --abort` 后按当前代码继续构建，同时在 Actions 日志里留一条 warning。这样即使上游大改，你的源也不会整夜断掉，只是拿不到上游的新功能。

真冲突了，本地处理一次：

```bash
git fetch upstream
git merge upstream/main        # 看冲突在哪个文件
# 解决冲突，重点看 NetworkProxyPatch.kt 里那两行插入是否还在
git add -A && git commit
git push
```

我们的改动九成是新增文件，只有 `NetworkProxyPatch.kt` 里插了几行指令，冲突概率很低。

## 签名与首次迁移

- 私钥只存在 GitHub Actions Secret `LP_SIGNING_KEY`，公钥在仓库根目录的 `lp-signing.pub`。每次构建都用同一把密钥签名，签名内嵌在 mpp 的 ZIP comment 里。
- 早期 `2.5.x` 包没有正确配置公钥。第一次从旧源升级到签名版时，如果 Manager 提示「密钥已更改」，点那条警告核对新公钥指纹为 `c74e 719d 4cfd f7b5`，确认信任即可；也可以删除这个源后重新添加。官方 Morphe Patches 源不要动。
- 后续更新必须继续使用同一密钥；脚本缺少 Secret 时会直接停止发布，不会退回未签名包。

## 已知限制

- **Release 里的 mpp 每次被删了重建**，所以下载链接固定是 `.../releases/download/lp-latest/patches-<版本>-lp.mpp`，但同一个 tag 下同一时刻只有一个 mpp。已经装好的旧包不受影响。
- **首次 push 后要等 CI 跑完**（约 6–8 分钟）才会有 `patches-bundle.json` 和 Release。在那之前加源会报 `Metadata N/A`。

## 版权提醒

上游是 GPL-3.0，且带第 7 条商标限制：fork 必须换名，产物里不能出现 Morphe / MorpheApp 的字样和 logo。workflow 里打包名已经用的是 `LP Patches`。自己用无所谓，公开分发前把名字、图标、`custom-branding` 都换掉。