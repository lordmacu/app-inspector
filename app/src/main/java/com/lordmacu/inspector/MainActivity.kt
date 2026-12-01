package com.lordmacu.inspector

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import com.lordmacu.inspector.ui.AppsScreen
import com.lordmacu.inspector.ui.AppsViewModel

class MainActivity : ComponentActivity() {
    private val vm: AppsViewModel by viewModels()
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { MaterialTheme { AppsScreen(vm) } }
        // Solo mientras la pantalla se ve: nada de consultas al daemon ni a SQLite en segundo plano.
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { vm.pollWhileVisible() } }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshPermissions()
    }
}
