package com.appevol.agentsterm

import android.app.Application
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.di.DefaultAppContainer

/** Application entry point owning the process-wide [AppContainer]. */
class AgentsTermApplication : Application() {
    val container: AppContainer by lazy { DefaultAppContainer(this) }
}
