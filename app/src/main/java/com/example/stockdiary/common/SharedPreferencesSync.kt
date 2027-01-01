package com.example.stockdiary.common

import android.content.SharedPreferences

/**
 * 同步落盘 SharedPreferences 编辑（commit）。
 *
 * 抽出来是为了让 save/clear/迁移共用同一落盘口径，也便于单测用一个
 * 记录 commit 调用的内存版 Editor 验证「确实走同步落盘而非 apply」。
 * 返回值表示**是否真正写盘成功**；SharedPreferences 先在内存生效、写盘失败也读得回，
 * 所以调用方必须看这个返回值，不能靠读回判断。
 *
 * 说明：原先放在 data/importer 包下（随币安凭据存储实现），但它是通用的
 * SharedPreferences 工具，被 data/price、data/dividend 跨包引用，
 * 制造了 price⇄importer、dividend⇄importer 两条循环依赖边，故搬入 common。
 */
internal fun commitSync(editor: SharedPreferences.Editor): Boolean = editor.commit()
