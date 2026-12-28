package com.example.cloudplayx

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.example.cloudplayx.databinding.ActivityDriveBinding

class DriveActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDriveBinding
    private lateinit var viewModel: MainViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDriveBinding.inflate(layoutInflater)
        setContentView(binding.root)
        viewModel = MainViewModel(application)

        binding.mountGoogle.setOnClickListener {
            viewModel.connectGoogle()
            val intent = Intent(this, WebAuthActivity::class.java).apply {
                putExtra("provider", "google_drive")
            }
            startActivity(intent)
        }

        binding.mountTerabox.setOnClickListener {
            viewModel.connectTeraBox()
            val intent = Intent(this, WebAuthActivity::class.java).apply {
                putExtra("provider", "terabox")
            }
            startActivity(intent)
        }

        binding.openMountedDrive.setOnClickListener {
            startActivity(Intent(this, TeraBoxBrowserActivity::class.java))
        }

        viewModel.googleState.observe(this) { state ->
            binding.mountGoogle.isEnabled = state != ProviderState.CONNECTING
            binding.mountGoogle.text = if (state == ProviderState.CONNECTED) {
                getString(R.string.google_connected)
            } else {
                getString(R.string.connect_google_drive)
            }
            updateStatusText()
        }

        viewModel.teraboxState.observe(this) { state ->
            binding.mountTerabox.isEnabled = state != ProviderState.CONNECTING
            binding.mountTerabox.text = if (state == ProviderState.CONNECTED) {
                getString(R.string.terabox_connected)
            } else {
                getString(R.string.connect_terabox)
            }
            binding.openMountedDrive.isEnabled = state == ProviderState.CONNECTED
            updateStatusText()
        }
    }

    override fun onResume() {
        super.onResume()
        val hasGoogle = !viewModel.authManager.getToken(AuthManager.Provider.GOOGLE_DRIVE).isNullOrBlank()
        val hasTeraBox = !viewModel.authManager.getToken(AuthManager.Provider.TERA_BOX).isNullOrBlank()
        if (hasGoogle) viewModel.onGoogleConnected() else viewModel.googleState.value = ProviderState.DISCONNECTED
        if (hasTeraBox) {
            viewModel.driveManager.mount("terabox", viewModel.authManager.getTeraBoxHost())
            viewModel.onTeraBoxConnected()
            CloudDocumentsProvider.notifyRootsChanged(this)
        } else {
            viewModel.teraboxState.value = ProviderState.DISCONNECTED
        }
    }

    private fun updateStatusText() {
        val connected = mutableListOf<String>()
        if (viewModel.googleState.value == ProviderState.CONNECTED) connected.add("Google Drive")
        if (viewModel.teraboxState.value == ProviderState.CONNECTED) connected.add("TeraBox (Mounted)")
        binding.status.text = if (connected.isEmpty()) {
            getString(R.string.no_drive_mounted)
        } else {
            "Connected: ${connected.joinToString(", ")}"
        }
    }
}
