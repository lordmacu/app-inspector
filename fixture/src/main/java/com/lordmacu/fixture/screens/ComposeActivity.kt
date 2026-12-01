package com.lordmacu.fixture.screens

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.delay

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ComposeActivity : ComponentActivity() {
    private var done = false // por instancia: cada lanzamiento loguea scenario-done

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val auto = intent.getBooleanExtra("auto", false)
        setContent {
            val nav = rememberNavController()
            NavHost(nav, startDestination = "inicio", modifier = Modifier.semantics { testTagsAsResourceId = true }) {
                composable("inicio") {
                    LaunchedEffect(Unit) {
                        if (!done) { done = true; ScreensScenario.step("inicio"); android.util.Log.i("fixture", "scenario-done") }
                        else android.util.Log.i("fixture", "fx-screen inicio-vuelta")
                    }
                    Column(Modifier.safeDrawingPadding()) {
                        Text("Inicio")
                        Button(onClick = { nav.navigate("detalle/7") }, modifier = Modifier.testTag("ir_detalle")) { Text("Ir a detalle") }
                    }
                }
                composable("detalle/{id}") {
                    LaunchedEffect(Unit) { ScreensScenario.step("detalle/{id}") }
                    Text("Detalle 7")
                }
            }
            if (auto) LaunchedEffect(Unit) {
                delay(800); nav.navigate("detalle/7")
                delay(800); nav.popBackStack(); ScreensScenario.step("pop")
            }
        }
    }
}
