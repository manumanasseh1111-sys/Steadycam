package com.example.steadycam.core

sealed class SteadyCamEvent {
    data class Info(val message: String) : SteadyCamEvent()
    data class Warning(val message: String) : SteadyCamEvent()
    data class Error(val title: String, val detail: String, val recoverable: Boolean = true) : SteadyCamEvent()
}
