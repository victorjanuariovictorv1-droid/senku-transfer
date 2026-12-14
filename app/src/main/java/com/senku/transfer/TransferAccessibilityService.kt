package com.senku.transfer

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TransferAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "SenkuTransfer"
        private const val PORTA = 8765
        private const val TIMEOUT_SEGUNDOS = 35L
    }

    private var servidorIniciado = false
    private var ultimoTextoProcessado: String? = null

    private data class PedidoTransferencia(
        val numero: String,
        val mb: Int,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var resultado: JSONObject? = null
    )

    // Fila: so processamos uma transferencia de cada vez (o telefone so tem uma linha USSD).
    private val filaPedidos = ArrayBlockingQueue<PedidoTransferencia>(10)
    private val pedidoAtual = AtomicReference<PedidoTransferencia?>(null)
    private val etapaAtual = AtomicReference<String>("OCIOSO")

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Servico de Acessibilidade conectado.")
        iniciarServidorSeNecessario()
        iniciarProcessadorDeFila()
    }

    private fun iniciarServidorSeNecessario() {
        if (servidorIniciado) return
        servidorIniciado = true
        Thread {
            try {
                val servidor = ServerSocket(PORTA)
                Log.i(TAG, "Servidor HTTP a escutar em 127.0.0.1:$PORTA")
                while (true) {
                    val socket = servidor.accept()
                    Thread { tratarConexao(socket) }.start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro no servidor HTTP: ${e.message}", e)
            }
        }.start()
    }

    private fun iniciarProcessadorDeFila() {
        Thread {
            while (true) {
                try {
                    val pedido = filaPedidos.take()
                    pedidoAtual.set(pedido)
                    ultimoTextoProcessado = null
                    etapaAtual.set("DISCANDO")
                    Log.i(TAG, "Processando pedido: numero=${pedido.numero} mb=${pedido.mb}")

                    try {
                        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode("*162#")))
                        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        startActivity(intent)
                    } catch (e: SecurityException) {
                        finalizarPedido(pedido, false, "Permissao de chamada (CALL_PHONE) nao concedida.")
                        continue
                    }

                    val completou = pedido.latch.await(TIMEOUT_SEGUNDOS, TimeUnit.SECONDS)
                    if (!completou) {
                        finalizarPedido(pedido, false, "Tempo esgotado a espera da resposta do USSD.")
                    }
                } catch (e: InterruptedException) {
                    // ignore
                } catch (e: Exception) {
                    Log.e(TAG, "Erro no processador de fila: ${e.message}", e)
                } finally {
                    pedidoAtual.set(null)
                    etapaAtual.set("OCIOSO")
                }
            }
        }.start()
    }

    private fun finalizarPedido(pedido: PedidoTransferencia, sucesso: Boolean, mensagem: String) {
        if (pedido.resultado != null) return
        pedido.resultado = JSONObject().apply {
            put("sucesso", sucesso)
            put("mensagem", mensagem)
        }
        pedido.latch.countDown()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pedido = pedidoAtual.get() ?: return
        if (pedido.resultado != null) return

        val root = rootInActiveWindow ?: return
        val textoTela = extrairTextoCompleto(root)
        if (textoTela.isBlank()) return

        if (textoTela == ultimoTextoProcessado) return
        Log.d(TAG, "Texto da tela: $textoTela")

        when {
            textoTela.contains("Servicos de Internet", ignoreCase = true) ||
            textoTela.contains("Serviços de Internet", ignoreCase = true) -> {
                if (textoTela.contains("WFTTI", ignoreCase = true)) {
                    ultimoTextoProcessado = textoTela
                    preencherEEnviar(root, "7")
                }
            }
            textoTela.contains("Transferir Megas", ignoreCase = true) -> {
                ultimoTextoProcessado = textoTela
                preencherEEnviar(root, "2")
            }
            textoTela.contains("Quantos megas pretendes transferir", ignoreCase = true) -> {
                ultimoTextoProcessado = textoTela
                preencherEEnviar(root, pedido.mb.toString())
            }
            textoTela.contains("numero do recipiente", ignoreCase = true) ||
            textoTela.contains("número do recipiente", ignoreCase = true) -> {
                ultimoTextoProcessado = textoTela
                preencherEEnviar(root, pedido.numero)
            }
            textoTela.contains("Transferiste com sucesso", ignoreCase = true) -> {
                ultimoTextoProcessado = textoTela
                finalizarPedido(pedido, true, textoTela.trim())
                fecharDialogoSeExistir(root)
            }
            textoTela.contains("erro", ignoreCase = true) ||
            textoTela.contains("invalido", ignoreCase = true) ||
            textoTela.contains("inválido", ignoreCase = true) ||
            textoTela.contains("falhou", ignoreCase = true) ||
            textoTela.contains("nao e possivel", ignoreCase = true) ||
            textoTela.contains("não é possível", ignoreCase = true) -> {
                ultimoTextoProcessado = textoTela
                finalizarPedido(pedido, false, textoTela.trim())
                fecharDialogoSeExistir(root)
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Servico de Acessibilidade interrompido.")
    }

    private fun extrairTextoCompleto(no: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        fun percorrer(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (!n.text.isNullOrBlank()) {
                sb.append(n.text).append(" | ")
            }
            for (i in 0 until n.childCount) {
                percorrer(n.getChild(i))
            }
        }
        percorrer(no)
        return sb.toString()
    }

    private fun encontrarEditText(no: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (no == null) return null
        if (no.className == "android.widget.EditText") return no
        for (i in 0 until no.childCount) {
            val encontrado = encontrarEditText(no.getChild(i))
            if (encontrado != null) return encontrado
        }
        return null
    }

    private fun encontrarNoClicavelPorTexto(no: AccessibilityNodeInfo?, texto: String): AccessibilityNodeInfo? {
        if (no == null) return null
        if (no.text?.toString()?.trim()?.equals(texto, ignoreCase = true) == true) {
            var atual: AccessibilityNodeInfo? = no
            var tentativas = 0
            while (atual != null && !atual.isClickable && tentativas < 6) {
                atual = atual.parent
                tentativas++
            }
            return atual ?: no
        }
        for (i in 0 until no.childCount) {
            val encontrado = encontrarNoClicavelPorTexto(no.getChild(i), texto)
            if (encontrado != null) return encontrado
        }
        return null
    }

    private fun preencherEEnviar(root: AccessibilityNodeInfo, valor: String) {
        try {
            val campo = encontrarEditText(root)
            if (campo != null) {
                val args = Bundle()
                args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    valor
                )
                campo.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } else {
                Log.w(TAG, "Campo de texto nao encontrado para preencher '$valor'")
            }

            Thread.sleep(150)

            val botaoEnviar = encontrarNoClicavelPorTexto(root, "Enviar")
            if (botaoEnviar != null) {
                botaoEnviar.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else {
                Log.w(TAG, "Botao 'Enviar' nao encontrado.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao preencher/enviar: ${e.message}", e)
        }
    }

    private fun fecharDialogoSeExistir(root: AccessibilityNodeInfo) {
        try {
            val botaoOk = encontrarNoClicavelPorTexto(root, "OK")
                ?: encontrarNoClicavelPorTexto(root, "Cancelar")
            botaoOk?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun tratarConexao(socket: Socket) {
        socket.use { s ->
            try {
                val input = BufferedReader(InputStreamReader(s.getInputStream()))
                val linhaRequisicao = input.readLine() ?: return
                var contentLength = 0
                var linha: String?
                while (true) {
                    linha = input.readLine()
                    if (linha.isNullOrEmpty()) break
                    if (linha.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = linha.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }

                val corpo = StringBuilder()
                if (contentLength > 0) {
                    val buffer = CharArray(contentLength)
                    var lidos = 0
                    while (lidos < contentLength) {
                        val n = input.read(buffer, lidos, contentLength - lidos)
                        if (n == -1) break
                        lidos += n
                    }
                    corpo.append(buffer, 0, lidos)
                }

                val output = s.getOutputStream()

                when {
                    linhaRequisicao.startsWith("GET /status") -> {
                        responderJson(output, 200, JSONObject().apply {
                            put("ok", true)
                            put("etapa", etapaAtual.get())
                        })
                    }
                    linhaRequisicao.startsWith("POST /transferir") -> {
                        tratarPedidoTransferencia(corpo.toString(), output)
                    }
                    else -> {
                        responderJson(output, 404, JSONObject().apply {
                            put("erro", "rota nao encontrada")
                        })
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao tratar conexao: ${e.message}", e)
            }
        }
    }

    private fun tratarPedidoTransferencia(corpoJson: String, output: OutputStream) {
        try {
            val json = JSONObject(corpoJson)
            val numero = json.getString("numero")
            val mb = json.getInt("mb")

            if (pedidoAtual.get() != null) {
                responderJson(output, 409, JSONObject().apply {
                    put("sucesso", false)
                    put("mensagem", "Ja existe uma transferencia em curso. Tenta novamente em instantes.")
                })
                return
            }

            val pedido = PedidoTransferencia(numero = numero, mb = mb)
            val aceito = filaPedidos.offer(pedido)
            if (!aceito) {
                responderJson(output, 503, JSONObject().apply {
                    put("sucesso", false)
                    put("mensagem", "Fila cheia, tenta novamente.")
                })
                return
            }

            val completou = pedido.latch.await(TIMEOUT_SEGUNDOS + 5, TimeUnit.SECONDS)
            val resultado = pedido.resultado ?: JSONObject().apply {
                put("sucesso", false)
                put("mensagem", "Tempo esgotado.")
            }
            responderJson(output, if (resultado.optBoolean("sucesso")) 200 else 500, resultado)
        } catch (e: Exception) {
            responderJson(output, 400, JSONObject().apply {
                put("sucesso", false)
                put("mensagem", "Pedido invalido: ${e.message}")
            })
        }
    }

    private fun responderJson(output: OutputStream, codigo: Int, json: JSONObject) {
        val corpo = json.toString().toByteArray(Charsets.UTF_8)
        val textoStatus = if (codigo == 200) "OK" else "ERRO"
        val cabecalho = "HTTP/1.1 $codigo $textoStatus\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${corpo.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(cabecalho.toByteArray(Charsets.UTF_8))
        output.write(corpo)
        output.flush()
    }
}
