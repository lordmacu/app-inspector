package com.lordmacu.inspector

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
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
    }

    override fun onResume() {
        super.onResume()
        vm.refreshPermissions()
        vm.refreshSessions()
    }
}
