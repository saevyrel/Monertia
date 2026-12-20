package com.monertia.core.notification

/** 用精确包名同时决定通知入口和解析渠道。显示名、开关标识和账本渠道各自独立。 */
enum class PlatformGroup { PAYMENT, BANK, CARRIER }

enum class NotificationPlatform(
    val label: String,
    val group: PlatformGroup,
    val packages: Set<String>,
    val channel: String = label,
    val enabledByDefault: Boolean = true
) {
    WECHAT("微信", PlatformGroup.PAYMENT, setOf("com.tencent.mm")),
    ALIPAY("支付宝", PlatformGroup.PAYMENT, setOf("com.eg.android.AlipayGphone")),
    UNIONPAY("云闪付", PlatformGroup.PAYMENT, setOf("com.unionpay")),
    JD("京东", PlatformGroup.PAYMENT, setOf("com.jingdong.app.mall")),
    JD_FINANCE("京东金融", PlatformGroup.PAYMENT, setOf("com.jd.jrapp"), channel = "京东", enabledByDefault = false),
    MEITUAN("美团", PlatformGroup.PAYMENT, setOf("com.sankuai.meituan", "com.sankuai.meituan.takeoutnew")),
    DOUYIN("抖音", PlatformGroup.PAYMENT, setOf("com.ss.android.ugc.aweme")),
    PDD("拼多多", PlatformGroup.PAYMENT, setOf("com.xunmeng.pinduoduo"), enabledByDefault = false),

    ICBC("工商银行", PlatformGroup.BANK, setOf("com.icbc", "com.icbc.mobilebank")),
    CCB("建设银行", PlatformGroup.BANK, setOf("com.chinamworld.main", "com.ccb")),
    ABC("农业银行", PlatformGroup.BANK, setOf("com.android.bankabc")),
    BOC("中国银行", PlatformGroup.BANK, setOf("com.boc.bocsoft", "com.chinamworld.bocmbci")),
    CMB("招商银行", PlatformGroup.BANK, setOf("cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity")),
    BOCOM("交通银行", PlatformGroup.BANK, setOf("com.bankcomm.Bankcomm", "com.bocom", "com.bankcomm.maidanba")),
    SPDB("浦发银行", PlatformGroup.BANK, setOf("com.spdb", "com.spdbccc.app")),
    CIB("兴业银行", PlatformGroup.BANK, setOf("com.cib.cibmb", "com.cib.xyyh")),
    CMBC("民生银行", PlatformGroup.BANK, setOf("com.cmbc.cc.mbank", "com.cmbc", "cn.com.cmbc.newmbank")),
    PINGAN("平安银行", PlatformGroup.BANK, setOf("com.pingan.bank", "com.pingan.paces.ccms")),
    CEB("光大银行", PlatformGroup.BANK, setOf("com.cebbank.mobile.cemb")),
    PSBC("邮储银行", PlatformGroup.BANK, setOf("com.psbc.mbank")),

    MOBILE("中国移动", PlatformGroup.CARRIER, setOf("com.greenpoint.android.mc10086.activity")),
    UNICOM("中国联通", PlatformGroup.CARRIER, setOf("com.sinovatech.unicom.ui"));

    companion object {
        private val byPackage = buildMap {
            for (platform in NotificationPlatform.entries) for (pkg in platform.packages) {
                check(put(pkg, platform) == null) { "Duplicate notification package: $pkg" }
            }
        }

        fun resolve(packageName: String): NotificationPlatform? = byPackage[packageName]
    }
}
