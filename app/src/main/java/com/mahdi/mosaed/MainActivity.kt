package com.mahdi.mosaed

/** Full-screen chat — opens when you tap the app icon. */
class MainActivity : ChatBase() {
    override val layoutId = R.layout.activity_home
    override val isSheet = false
}
