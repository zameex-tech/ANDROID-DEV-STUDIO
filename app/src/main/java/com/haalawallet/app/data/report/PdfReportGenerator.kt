package com.haalawallet.app.data.report

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import com.haalawallet.app.domain.MoneyParser
import java.io.File
import java.io.FileOutputStream

object PdfReportGenerator {
    fun generate(context: Context, title: String, sections: List<Pair<String, String>>): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val file = File(dir, "haala_${System.currentTimeMillis()}.pdf")
        val document = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
        val page = document.startPage(pageInfo)
        val canvas = page.canvas
        val titlePaint = Paint().apply { textSize = 18f; isFakeBoldText = true }
        val textPaint = Paint().apply { textSize = 11f }
        canvas.drawText(title, 40f, 50f, titlePaint)
        var y = 82f
        sections.forEach { (label, value) ->
            canvas.drawText(label, 40f, y, textPaint)
            canvas.drawText(value, 250f, y, textPaint)
            y += 24f
            if (y > 800f) return@forEach
        }
        document.finishPage(page)
        FileOutputStream(file).use { document.writeTo(it) }
        document.close()
        return file
    }
}
