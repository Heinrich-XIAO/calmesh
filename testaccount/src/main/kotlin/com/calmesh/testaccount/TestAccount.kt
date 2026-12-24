package com.calmesh.testaccount

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle

/** Signs in "alt". The calendar provider deletes calendars whose account does not exist, so the test needs a real one. */
class AddAccount : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        AccountManager.get(this).addAccountExplicitly(Account("alt", "com.calmesh.test"), null, null)
        finish()
    }
}

class Authenticator : Service() {
    override fun onBind(intent: Intent) = Stub(this).iBinder!!
}

class Stub(c: Context) : AbstractAccountAuthenticator(c) {
    override fun editProperties(r: AccountAuthenticatorResponse?, t: String?) = null
    override fun addAccount(r: AccountAuthenticatorResponse?, t: String?, a: String?, f: Array<out String>?, o: Bundle?) = null
    override fun confirmCredentials(r: AccountAuthenticatorResponse?, a: Account?, o: Bundle?) = null
    override fun getAuthToken(r: AccountAuthenticatorResponse?, a: Account?, t: String?, o: Bundle?) = null
    override fun getAuthTokenLabel(t: String?) = null
    override fun updateCredentials(r: AccountAuthenticatorResponse?, a: Account?, t: String?, o: Bundle?) = null
    override fun hasFeatures(r: AccountAuthenticatorResponse?, a: Account?, f: Array<out String>?) = null
}
