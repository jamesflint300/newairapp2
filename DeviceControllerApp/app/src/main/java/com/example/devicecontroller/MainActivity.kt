package com.example.devicecontroller

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class DeviceItem(val id: String, val model: String, val androidVer: String)

class MainActivity : AppCompatActivity() {

    private val serverUrl = "https://npm-install-bkhv.onrender.com"
    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val deviceList = ArrayList<DeviceItem>()
    private lateinit var adapter: DeviceAdapter
    private lateinit var tvCount: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var tvEmpty: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var isFetching = false
    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            fetchOnlineDevices(silent = true)
            handler.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvCount = findViewById(R.id.tvCount)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        tvEmpty = findViewById(R.id.tvEmpty)
        val btnRefresh = findViewById<Button>(R.id.btnRefresh)
        val lvDevices = findViewById<ListView>(R.id.lvDevices)

        adapter = DeviceAdapter()
        lvDevices.adapter = adapter

        lvDevices.setOnItemClickListener { _, _, position, _ ->
            val device = deviceList[position]
            val intent = Intent(this, DeviceControlActivity::class.java).apply {
                putExtra("CONTROL_URL", "$serverUrl/control/${device.id}")
                putExtra("DEVICE_NAME", device.model)
            }
            startActivity(intent)
        }

        btnRefresh.setOnClickListener {
            fetchOnlineDevices(silent = false)
        }
    }

    override fun onResume() {
        super.onResume()
        fetchOnlineDevices(silent = false)
        handler.removeCallbacks(autoRefreshRunnable)
        handler.postDelayed(autoRefreshRunnable, 5000)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(autoRefreshRunnable)
    }

    private fun fetchOnlineDevices(silent: Boolean) {
        if (isFetching) return
        isFetching = true
        if (!silent) {
            tvServerStatus.text = "● সার্ভারের সাথে কানেক্ট হচ্ছে..."
        }

        val req = Request.Builder().url("$serverUrl/api/devices").build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                isFetching = false
                runOnUiThread {
                    tvServerStatus.text = "● সার্ভার জাগছে... অনুগ্রহ করে অপেক্ষা করুন"
                }
            }

            override fun onResponse(call: Call, response: Response) {
                isFetching = false
                val body = response.body?.string() ?: ""
                try {
                    val arr = JSONObject(body).getJSONArray("devices")
                    val fresh = ArrayList<DeviceItem>()
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        fresh.add(
                            DeviceItem(
                                id = item.getString("id"),
                                model = item.optString("model", item.getString("id")),
                                androidVer = item.optString("android", "")
                            )
                        )
                    }
                    runOnUiThread {
                        tvServerStatus.text = "● সার্ভার অনলাইন (সংযুক্ত)"
                        deviceList.clear()
                        deviceList.addAll(fresh)
                        tvCount.text = "অনলাইন ডিভাইস: ${deviceList.size}টি"
                        tvEmpty.visibility = if (deviceList.isEmpty()) View.VISIBLE else View.GONE
                        adapter.notifyDataSetChanged()
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        tvServerStatus.text = "● সার্ভার চালু হচ্ছে (অপেক্ষা করুন)..."
                    }
                }
            }
        })
    }

    inner class DeviceAdapter : BaseAdapter() {
        override fun getCount(): Int = deviceList.size
        override fun getItem(position: Int): Any = deviceList[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_device, parent, false)
            val item = deviceList[position]
            view.findViewById<TextView>(R.id.tvModel).text = item.model
            view.findViewById<TextView>(R.id.tvSubtitle).text = "● অনলাইন • Android ${item.androidVer}"
            return view
        }
    }
}
