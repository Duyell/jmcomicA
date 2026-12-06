# OSS 更新镜像（GitHub Actions 全自动）

国内用户直连 GitHub 困难，应用内检查更新与 APK 下载走 OSS 镜像（国内可达），
GitHub 作为兜底。App 内双源逻辑（v1.5.0 起）：

1. **检查更新**：先拉 OSS `latest.json`，失败回退 GitHub API
2. **APK 下载**：先试 OSS 直链（`.bin` 对象），失败回退 GitHub release 资产
3. **浏览器降级**：更新弹窗提供「用浏览器打开 Release 页」

## 发布流程（自动，无需手动上传）

`.github/workflows/oss-mirror.yml`：

- 每次 GitHub Release 发布（`gh release create`）自动触发
- 历史 Release 补传：仓库 Actions 页 → Run workflow → 填 tag（如 `v1.4.9`）
- 工作流步骤：拉 Release 元数据 → 下载 APK 资产 → 生成 latest.json →
  ossutil 上传 APK（改存 `.bin`）+ latest.json（均公共读）→ 匿名读取校验

## OSS 信息

| 项 | 值 |
|---|---|
| Bucket | `huangyucheng-jmcomicapp-realease-apk`（名称含拼写"realease"，勿改） |
| 地域 | 华北2（北京）`oss-cn-beijing` |
| 访问权限 | 对象级公共读（工作流上传时 set-acl public-read） |
| 仓库 Secrets | `ALIYUN_AK` / `ALIYUN_SK`（RAM 子账号，仅需该 bucket PutObject/GetObject） |

## 为什么 APK 存成 .bin

阿里云禁止用 OSS 默认域名公网分发 `.apk` 后缀对象
（错误码 `ApkDownloadForbidden`，官方解法是绑自定义域名 + ICP 备案）。
对象改存 `JMComicPdf-vX.Y.Z.bin` 即不触发限制；App 端下载后本地仍落为
`.apk` 安装，安装流程不受影响。App 与 CI 两侧都遵循此约定。

## 验证

- 浏览器打开 `https://huangyucheng-jmcomicapp-realease-apk.oss-cn-beijing.aliyuncs.com/latest.json` 应返回 JSON
- App 设置页「检查更新」logcat 出现 `update check via OSS: ...`
