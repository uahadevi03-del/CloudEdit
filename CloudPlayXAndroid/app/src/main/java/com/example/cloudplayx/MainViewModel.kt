package com.example.cloudplayx

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class ProviderState { DISCONNECTED, CONNECTING, CONNECTED }

class MainViewModel(application: Application) : AndroidViewModel(application) {
    val authManager = AuthManager(application)
    val driveManager = CloudDriveManager(application)

    private val _googleState = MutableLiveData(ProviderState.DISCONNECTED)
    val googleState: MutableLiveData<ProviderState> get() = _googleState

    private val _teraboxState = MutableLiveData(ProviderState.DISCONNECTED)
    val teraboxState: MutableLiveData<ProviderState> get() = _teraboxState

    private val _cacheSize = MutableLiveData(0L)
    val cacheSize: MutableLiveData<Long> get() = _cacheSize

    private val _cloudSize = MutableLiveData(0L)
    val cloudSize: MutableLiveData<Long> get() = _cloudSize

    fun connectGoogle() {
        _googleState.value = ProviderState.CONNECTING
    }

    fun connectTeraBox() {
        _teraboxState.value = ProviderState.CONNECTING
    }

    fun onGoogleConnected() {
        _googleState.value = ProviderState.CONNECTED
        refreshStats()
    }

    fun onTeraBoxConnected() {
        _teraboxState.value = ProviderState.CONNECTED
        refreshStats()
    }

    fun refreshStats() = launch {
        _cacheSize.postValue(driveManager.cacheSizeBytes())
        _cloudSize.postValue(driveManager.cloudSizeBytes())
    }

    companion object {
        private fun launch(block: suspend () -> Unit) =
            CoroutineScope(Dispatchers.Default).launch { block() }
    }
}
