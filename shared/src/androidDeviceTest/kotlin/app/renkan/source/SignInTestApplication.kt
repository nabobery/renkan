package app.renkan.source

import android.app.Application

class SignInTestApplication : Application(), HasSignInPages {
    override val signInPages by lazy { SignInPages(this) }
}
