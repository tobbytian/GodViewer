package com.godviewer.app.shared

import com.google.gson.Gson
import com.google.gson.GsonBuilder

/**
 * 进程内共享的 [Gson] 单例（Gson 线程安全，避免在热路径和广播收发中反复创建实例）。
 */
object GvJson {
    val gson: Gson = GsonBuilder().create()
}
