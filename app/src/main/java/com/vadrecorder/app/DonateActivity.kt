package com.vadrecorder.app

import android.os.Bundle
import android.widget.ImageButton
import androidx.appcompat.app.AppCompatActivity

/** 赞赏页：展示赞赏码，感谢用户支持。 */
class DonateActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_donate)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
    }
}
