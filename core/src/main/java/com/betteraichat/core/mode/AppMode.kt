package com.betteraichat.core.mode

enum class AppMode(val displayName: String, val description: String) {
    CHAT("Chat", "Pure conversation, does not call any device tools"),
    PLAN("Plan", "Read-only analysis, execution tools disabled"),
    BUILD("Build", "Default mode, requires confirmation before running each tool"),
    MAX("Max", "Autonomous multi-step tool execution with deep reasoning")
}
