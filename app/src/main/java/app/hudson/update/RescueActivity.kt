package app.hudson.update

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.hudson.data.Graph
import app.hudson.ui.MainActivity
import app.hudson.ui.words
import kotlinx.coroutines.launch

/**
 * What opens instead of the app when a build keeps crashing (see [StartGuard]): one sentence and
 * the newest build. Plain Android views on purpose, so whatever broke the app cannot break this.
 */
class RescueActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Graph.init(applicationContext)
        fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
        fun words(size: Float) = TextView(this).apply { textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        val said = words(16f)
        val update = Button(this).apply { isAllCaps = false; text = "Look for an update" }
        val open = Button(this).apply {
            isAllCaps = false
            text = "Open Hudson anyway"
            setOnClickListener {
                StartGuard.tryAgain(this@RescueActivity)
                startActivity(Intent(this@RescueActivity, MainActivity::class.java))
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(48), dp(28), dp(48))
            setBackgroundColor(Color.BLACK)
            fun row(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
            addView(words(24f).apply { text = "Hudson keeps closing" }, row(0))
            addView(said, row(12))
            addView(update, row(28))
            addView(open, row(8))
        })
        val updates = Graph.updates
        fun look() = lifecycleScope.launch {
            said.text = "Looking for a newer version…"
            val asked = updates.check(force = true)
            if (updates.flow.value == UpdateState.None) said.text = if (asked) "There is no newer version yet." else "Could not look for a newer version."
        }
        lifecycleScope.launch {
            updates.flow.collect { state ->
                val now = state.words()
                if (now != null) said.text = "${now.title}\n${now.note}"
                update.text = if (now == null) "Look for an update" else "Update"
                update.isEnabled = now == null || now.action != null
                update.setOnClickListener { if (now == null) look() else updates.install() }
            }
        }
        if (savedInstanceState == null) look()
    }
}
