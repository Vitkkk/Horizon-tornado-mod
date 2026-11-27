package lab.cal.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import lab.cal.mobile.ui.CalRoot
import lab.cal.mobile.ui.CalViewModel
import lab.cal.mobile.ui.theme.CalTheme

class MainActivity : ComponentActivity() {
    private val vm: CalViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { CalTheme { CalRoot(vm) } }
    }
}
