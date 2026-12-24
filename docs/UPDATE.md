# 自动更新（GitHub Release + 国内镜像）

> 仓库名说明：`UpdatePolicy.REPO` 暂保留当前实际的 `John-L-CN/xiaozhi-speaker`，防止更新检查与资产下载 404；GitHub 仓库改名后需同步更新该常量与本文示例。

## 流程

```
应用启动（以及常驻进程每 6 小时一次的定时唤醒）
  └─ UpdateManager.autoCheck()（节流：24h 内最多一次联网检查，可在设置里关闭）
       ├─ GET https://gh-proxy.com/https://api.github.com/repos/John-L-CN/xiaozhi-speaker/releases/latest
       │     失败 → ghfast.top → ghproxy.net → api.github.com
       ├─ 比较 tag_name 与当前 versionName（数值比较，1.12.10 > 1.12.6）
       ├─ Lite 按支持的 ABI 选择 *-<abi>.apk，回退 *-universal.apk
       ├─ Full 只选择 *-armeabi-v7a-full.apk，无匹配时不跨版本类型更新
       ├─ 下载：镜像前缀 + browser_download_url，Range 断点续传，镜像间自动切换
       ├─ 校验：SHA-256（Release asset digest）→ 包名 → versionCode（必须更高）→ 签名证书
       └─ 落盘 files/updates/<asset>，发通知；用户在「关于与自检 → 软件更新」点安装
              └─ Android 8+ 无「安装未知应用」权限时先跳系统设置，返回后自动继续
```

## 关键类

| 类 | 职责 |
|---|---|
| `update/UpdatePolicy` | 纯逻辑：镜像列表、URL 拼接、版本比较、ABI 资产选择；有 JVM 单测 |
| `update/UpdateManager` | 单线程后台检查/下载/校验、状态机、持久化、拉起安装器 |
| `update/UpdateFileProvider` | Android 7.0+ 只读 `content://` 暴露私有目录里的 APK，防止路径穿越 |
| `update/UpdateNotifier` | `tangbao_update` 通知通道，下载完成后点击进入更新页 |
| `AboutActivity` | 「软件更新」区：开关、状态、检查/安装按钮 |

## 配置

`Prefs` 默认配置新增：

```json
"update": { "enabled": true }
```

- `update.enabled=false`：停止启动自动检查与失败自动重试；手动检查仍会下载。
- 调试包（`FLAG_DEBUGGABLE`，包名 `com.tangbao.speaker.debug`）不执行自动检查和下载，避免拿正式包覆盖调试包。

## 镜像说明

默认顺序（`UpdatePolicy.MIRRORS`）：

1. `https://gh-proxy.com/`
2. `https://ghfast.top/`
3. `https://ghproxy.net/`
4. 空串（GitHub 源站）

镜像只做 HTTPS 转发，不保存私有凭据。Release 元数据与 APK 都可能经过第三方镜像，因此最终信任锚是 Android 签名校验：APK 的签名证书必须与当前安装包一致，且包名相同、versionCode 更高。

发布时保留 Lite 的旧后缀，兼容版使用 `糖包-vX.Y.Z-armeabi-v7a-full.apk`，避免旧客户端按 ABI 后缀误选。版本号取自发布 tag。用户主动切换版本类型时需手动安装。

## 测试

```bash
# 纯逻辑单测（版本比较 / 镜像 URL / ABI 选择）
cd android
gradle :app:testLiteDebugUnitTest --tests 'com.tangbao.speaker.update.UpdatePolicyTest'

# Release 构建（含 R8/Manifest/Provider 检查）
gradle :app:assembleRelease
```

镜像连通性手工检查：

```bash
curl -L 'https://gh-proxy.com/https://api.github.com/repos/John-L-CN/xiaozhi-speaker/releases/latest'
curl -L -r 0-1023 'https://gh-proxy.com/https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.12.4/xiaozhi-speaker-1.12.4-armeabi-v7a.apk'
```
