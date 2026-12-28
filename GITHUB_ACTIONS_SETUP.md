# GitHub Actions 自动构建签名设置

## ⚠️ 关于旧签名密钥泄露

旧版本仓库曾提交 `keystore_base64.txt` 与明文口令，该密钥**已视为泄露**：

1. 用 `keytool` 生成新的 release keystore，并离线妥善保存 `.jks` 文件；
2. 新密钥无法覆盖安装旧密钥签名的 APK，需安排用户卸载重装或过渡方案；
3. 若仓库曾推送到远端，需用 `git filter-repo` / BFG 清理历史中的 `keystore_base64.txt` 与旧口令，再更新远端；
4. 不要再把 `.jks`、Base64 文本或口令写入任何被 Git 跟踪的文件。

## 1. 设置 GitHub Secrets

在仓库 `Settings → Secrets and variables → Actions → Secrets → New repository secret` 添加：

| Secret 名称 | 值 |
| --- | --- |
| `KEYSTORE_BASE64` | 新 `.jks` 文件的 Base64 内容（`base64 -w0 release.jks`） |
| `KEYSTORE_PASSWORD` | 新 keystore 密码 |
| `KEY_ALIAS` | 新 key 别名 |
| `KEY_PASSWORD` | 新 key 密码 |

4 项必须全部配置；缺失时 Release 工作流会直接失败，不会用 debug 签名冒充发布包。

## 2. 本地签名（可选）

在本地 `local.properties`（已被 `.gitignore` 忽略，勿提交）添加：

```properties
# KEYSTORE_PATH removed (rotated 2026-12-28)
KEYSTORE_PASSWORD=你的密码
KEY_ALIAS=你的别名
KEY_PASSWORD=你的密码
```

`KEYSTORE_PATH` 相对于 `app` 模块目录解析；也可改用同名环境变量。

## 3. 触发 Release 构建

- 推送 `v*` tag（如 `v2.8.4`），或
- Actions → "Release" → "Run workflow" → 输入版本号

## 4. 工作流说明

- `build.yml`：推送到 `main` / PR 时构建 Debug APK 并上传 Artifact
- `release.yml`：校验 Secrets 完整性后构建签名 Release APK，生成 changelog 并创建 GitHub Release
