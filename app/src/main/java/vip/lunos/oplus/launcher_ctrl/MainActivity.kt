package vip.lunos.oplus.launcher_ctrl

import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.widget.TextView
import vip.lunos.oplus.launcher_ctrl.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Example of a call to a native method
        binding.sampleText.text = stringFromJNI()
    }

    /**
     * A native method that is implemented by the 'launcher_ctrl' native library,
     * which is packaged with this application.
     */
    external fun stringFromJNI(): String

    companion object {
        // Used to load the 'launcher_ctrl' library on application startup.
        init {
            System.loadLibrary("launcher_ctrl")
        }
    }
}