<div align="center">

<img src="assets/logo.svg" alt="Monertia Logo" width="96" height="96" />

# Monertia

**Make Numbers Money Again!**

付款时给你反馈，花钱前算清余地。<br/>
本机优先的开源 Android 预算与记账应用。

<p>
  <a href="https://github.com/saevyrel/Monertia/releases/latest">
    <img src="https://img.shields.io/github/v/release/saevyrel/Monertia?label=Release&color=1E3268&labelColor=253369" alt="Release" />
  </a>
  <a href="#下载与安装">
    <img src="https://img.shields.io/badge/Android-8.0%2B-1E3268?labelColor=253369" alt="Android 8.0+" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0--only-61DDC8?labelColor=253369" alt="GPL-3.0-only" />
  </a>
</p>

<p>
  <a href="https://github.com/saevyrel/Monertia/releases/tag/v0.13.10">
    <img src="https://img.shields.io/badge/%E4%B8%8B%E8%BD%BD-v0.13.10-253369?style=for-the-badge&logo=github" alt="下载 v0.13.10" />
  </a>
</p>

</div>

---

每笔消费都在改变你的预算。Monertia 让这些变化即时可见，让你随时知道今天还能花多少。

## 真实界面

<table>
  <tr>
    <td align="center" width="33%">
      <img src="assets/screenshots/today.png" alt="今日预算与资金概览" width="240" /><br/>
      <sub><b>今日概览</b> · 今天还能花与剩余资金</sub>
    </td>
    <td align="center" width="33%">
      <img src="assets/screenshots/ledger.png" alt="账本与自动记账明细" width="240" /><br/>
      <sub><b>清晰账本</b> · 自动入账明细与余额</sub>
    </td>
    <td align="center" width="33%">
      <img src="assets/screenshots/widgets.png" alt="桌面小组件" width="240" /><br/>
      <sub><b>桌面小组件</b> · 预计可用与近期应还</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="assets/screenshots/notifications.png" alt="预算常驻通知与财务变动普通通知" width="560" /><br/>
  <sub><b>预算常驻与财务变动通知</b> · 常驻通知实时显示额度进度，发生钱财变动时另发可点按核对的普通通知</sub>
</p>

<sub>演示界面使用虚构数据。</sub>

## 核心功能

- **付款自动记账**：识别微信、支付宝、银行动账通知与可选短信，入账后发一条普通财务通知，点按即可核对或撤销。
- **常驻通知与锁屏提醒**：预算状态会一直保留在通知栏，方便随时查看。部分 OriginOS 版本不会把这类常驻通知放到锁屏卡片里，这是系统显示规则。发生消费、收入、退款或还款时，Monertia 会另外发送一条普通通知作为锁屏提醒，金额仍按隐私设置处理。
- **三个桌面小组件**：把「今日」「预计可用」「近期应还」摆在桌面，不打开应用也能掌握近况。
- **动态预算**：随剩余资金、天数、固定支出、应急金和还款实时重算每天的参考额度。
- **账单与截图导入**：支持导入微信、支付宝账单，也支持用内置模型离线识别账单截图。多张截图会先按平台和账单类型整理，能识别美团月付“全部待还”页面中的月份、金额和还款日，也能识别账单分期和商品分期页面。混合批次会先按平台和账单类型分组，并在确认前提示重复项、金额冲突和可能的包含关系。
- **核对与加密备份**：提供账户对账、账本健康检查，以及可设口令的 `.mnbackup` 加密备份。

## 下载与安装

统一通过 **[GitHub Releases · v0.13.10](https://github.com/saevyrel/Monertia/releases/tag/v0.13.10)** 获取正式签名 APK（支持 **Android 8.0 及以上**）。

| 安装包 | 怎么选 |
| :--- | :--- |
| `Monertia-0.13.10-arm64-release.apk` | **推荐**，适用于绝大多数现代 Android 手机（体积更小） |
| `Monertia-0.13.10-universal-release.apk` | 兼容所有主流处理器架构（老机型或模拟器） |
| `SHA256SUMS.txt` | SHA-256 文件校验清单 |

<details>
<summary><b>验证安装包（官方签名指纹）</b></summary>

```text
4F:56:D5:C5:3B:C6:56:EF:73:F3:B8:81:09:64:BC:40:12:77:5C:D6:24:4D:09:20:A3:22:53:EC:E7:DE:CA:00
```

安装前可用 `apksigner verify --print-certs <apk>` 或 `SHA256SUMS.txt` 校验；安装后也可在 **「设置 → 关于 Monertia → 应用信息与签名」** 查看并复制实际指纹。

</details>

### 安装提示

- 首次安装可能出现系统「未知来源应用」提示，确认来自官方 GitHub Releases 且指纹一致即可继续。
- 通知使用权、可选短信与后台运行设置均由你主动开启，不授权也可纯手动记账。

## 隐私与安全

- **数据留在本机**：账本、账户与设置保存在本机私有存储，不使用系统自动备份。
- **无账号、无云端**：无需注册，不提供云端同步，不接入广告、统计或崩溃上报。
- **离线识图**：截图在本地内存中识别，不上传原图或识别文本。
- **加密备份**：导出的 `.mnbackup` 不包含通知原文。
- **克制的联网**：仅「检查更新」会联网向 GitHub 查询最新正式版，可随时关闭，不上传账本数据。

详见 [PRIVACY.md](PRIVACY.md)。

## 开源许可与联系

- **源代码协议**：[GNU GPL v3.0（`GPL-3.0-only`）](LICENSE)
- **相关文档**：[NOTICE](NOTICE) · [第三方许可证](THIRD_PARTY_LICENSES.md) · [商标说明](TRADEMARKS.md) · [隐私政策](PRIVACY.md)
- **问题与建议**：[GitHub Issues](https://github.com/saevyrel/Monertia/issues)（请勿粘贴真实账单、卡号或通知原文）
- **开发者**：**Saevyrel**（[GitHub](https://github.com/saevyrel)）
