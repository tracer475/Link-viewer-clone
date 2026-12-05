package com.linkecosystem.linkviewer.ui.library

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.data.model.DocumentType
import com.linkecosystem.linkviewer.data.model.PdfDocument
import com.linkecosystem.linkviewer.utils.Formatters
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Binds the shared document card (item_document_card.xml) so the Recent and
 * All files tabs render identical icons and metadata.
 */
internal object DocumentCardBinder {

    fun bind(view: View, doc: PdfDocument) {
        val docType = DocumentType.fromFilenameOrUri(doc.filename)

        val typeIcon = view.findViewById<ImageView>(R.id.doc_type_icon)
        val typeLabel = view.findViewById<TextView>(R.id.doc_type_label)
        val badge = view.findViewById<TextView>(R.id.pdf_badge)
        val filename = view.findViewById<TextView>(R.id.row_fname)
        val meta = view.findViewById<TextView>(R.id.row_fmeta)

        if (docType.isPowerPoint) {
            typeIcon?.setImageResource(R.drawable.ic_pptx_mark)
            typeLabel?.text = docType.label
            typeLabel?.setBackgroundColor(0xFFFF6600.toInt())
            badge?.setBackgroundResource(R.drawable.bg_pptx_badge)
            badge?.setTextColor(0xFFFF6600.toInt())
        } else {
            typeIcon?.setImageResource(R.drawable.ic_pdf_mark)
            typeLabel?.text = "PDF"
            typeLabel?.setBackgroundColor(0xFFE5342B.toInt())
            badge?.setBackgroundResource(R.drawable.bg_pdf_badge)
            badge?.setTextColor(0xFFE5342B.toInt())
        }

        val pages = if (doc.pageCount > 0) "${doc.pageCount}" else "?"
        badge?.text = pages

        val unit = if (docType.isPowerPoint) "slides" else "pg"
        val size = Formatters.fileSize(doc.fileSize)
        val opened = if (doc.lastOpened > 0) {
            " · opened ${SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(doc.lastOpened))}"
        } else {
            ""
        }

        filename?.text = doc.filename
        meta?.text = "$size · $pages $unit$opened"
    }
}
