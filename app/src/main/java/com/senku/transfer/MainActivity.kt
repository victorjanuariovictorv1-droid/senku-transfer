package com.senku.transfer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.TextView

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.btnAcessibilidade).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnPermissaoChamada).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), 1)
        }

        atualizarEstado()
    }

    override fun onResume() {
        super.onResume()
        atualizarEstado()
    }

    private fun atualizarEstado() {
        val servicoAtivo = isAccessibilityServiceEnabled()
        val permissaoChamada = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

        val txt = findViewById<TextView>(R.id.txtStatus)
        txt.text = buildString {
            append("Servico de Acessibilidade: ")
            append(if (servicoAtivo) "ATIVO" else "INATIVO (toca no botao abaixo)")
            append("\n\n")
            append("Permissao de Chamada: ")
            append(if (permissaoChamada) "CONCEDIDA" else "NAO CONCEDIDA")
            append("\n\n")
            append("Servidor local: 127.0.0.1:8765 (ativo quando o Servico de Acessibilidade esta ligado)")
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponentName = packageName + "/" + TransferAccessibilityService::class.java.name
        val enabledServicesSetting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServicesSetting)
        while (colonSplitter.hasNext()) {
            if (colonSplitter.next().equals(expectedComponentName, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
