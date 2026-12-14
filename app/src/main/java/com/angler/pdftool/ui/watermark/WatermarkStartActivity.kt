package com.angler.pdftool.ui.watermark

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.angler.pdftool.databinding.ActivityWatermarkStartBinding

/**
 * 水印功能区入口：加水印 / 去水印 两个子功能区。
 */
class WatermarkStartActivity : AppCompatActivity() {

    private lateinit var b: ActivityWatermarkStartBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWatermarkStartBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "水印"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        b.cardAdd.setOnClickListener {
            startActivity(Intent(this, WatermarkActivity::class.java))
        }
        b.cardRemove.setOnClickListener {
            startActivity(Intent(this, WatermarkRemoveActivity::class.java))
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}