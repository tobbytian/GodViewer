package com.godviewer.app.shared

const val GITHUB_PAGE_URL = "https://github.com/tobbytian/GodViewer"

/** GitHub Releases latest API（公开，无需 token） */
const val GITHUB_LATEST_RELEASE_API =
    "https://api.github.com/repos/tobbytian/GodViewer/releases/latest"

const val GITHUB_RELEASES_PAGE_URL = "$GITHUB_PAGE_URL/releases"

/** 图文教程（酷安动态），设置页「教程」入口打开 */
const val TUTORIAL_URL =
    "https://www.coolapk.com/feed/73629892?s=OTdhODczMTExNzY4MGYwZzZhYWZhNWY5ega1662"

/** Telegram 交流群（首页链接按钮打开） */
const val TELEGRAM_GROUP_URL = "https://t.me/GodViewer"

const val APP_FIELD_SHOW_BOUNDS = "APP_FIELD_SHOW_BOUNDS"

const val APP_FIELD_FORCE_CLICKABLE = "APP_FIELD_FORCE_CLICKABLE"

/** 标记模块自身注入的 View/Dialog，防止编辑模式拦截自己 */
const val IGNORE_HOOK = "GODVIEWER_IGNORE_HOOK"
