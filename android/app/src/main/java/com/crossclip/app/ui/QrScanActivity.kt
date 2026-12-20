package com.crossclip.app.ui

import android.content.pm.PackageManager
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import com.crossclip.app.R
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView

class QrScanActivity : CaptureActivity() {

    private var torchOn = false
    private lateinit var barcodeView: DecoratedBarcodeView

    override fun initializeContent(): DecoratedBarcodeView {
        setContentView(R.layout.activity_qr_scan)
        barcodeView = findViewById(R.id.zxing_barcode_scanner)

        findViewById<ImageButton>(R.id.btn_scan_back).setOnClickListener {
            finish()
        }

        val btnTorch = findViewById<TextView>(R.id.btn_scan_torch)
        val hasFlash = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
        if (!hasFlash) {
            btnTorch.visibility = View.GONE
        } else {
            btnTorch.setOnClickListener {
                torchOn = !torchOn
                if (torchOn) {
                    barcodeView.setTorchOn()
                    btnTorch.text = "关闭闪光灯"
                } else {
                    barcodeView.setTorchOff()
                    btnTorch.text = "开启闪光灯"
                }
            }
        }
        return barcodeView
    }
}
