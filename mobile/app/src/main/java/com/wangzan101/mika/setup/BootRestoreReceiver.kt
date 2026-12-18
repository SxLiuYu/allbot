package com.wangzan101.mika.setup

import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.setup.BootRestoreHandler
import com.wangzan101.mika.task.TriggerRuntime
import android.content.Context
import android.content.Intent
import android.app.AlarmManager

/** 开机、App 更新后的入口:清单里登记的是这个全名;实现在手机能力里。 */
class BootRestoreReceiver : BootRestoreHandler() {
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED) TriggerRuntime.rearm(context)
        // 开机/更新后局域网那种电脑连接开着就重新监听(USB 那种不跨重启:换了开机编号,这里已按关着算,上次的连接信息也清掉)
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            (context.applicationContext as com.wangzan101.mika.MikaApp).mcp.ensureRunning()
        }
        // App 更新会换掉助手用的 APK,旧的会被拒绝退出:已配对时不用用户再操作,直接把新助手拉起来
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            runCatching { PhoneServices.of(context).shellManager.need() }
        }
    }
}
