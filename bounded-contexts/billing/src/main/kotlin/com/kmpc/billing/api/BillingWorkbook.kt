package com.kmpc.billing.api

import com.kmpc.billing.application.port.read
import com.kmpc.billing.application.BillingContext
import com.kmpc.billing.application.RecordFilters
import com.kmpc.billing.application.blocked
import com.kmpc.billing.application.selectRecords
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.stream.XMLOutputFactory

private const val workbookNamespace = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

internal fun billingWorkbook(context: BillingContext, filter: RecordFilters): ByteArray {
    val selected = context.selectRecords(filter, "record:export")
    if (selected.rows.size > 50_000) blocked("EXPORT_LIMIT", "导出上限为 50000 行，请缩短查询范围")
    val content = ByteArrayOutputStream()
    ZipOutputStream(content).use { zip ->
        fun part(name: String, text: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        part("[Content_Types].xml", """
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
              <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
            </Types>
        """.trimIndent())
        val relationship = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val relNamespace = "http://schemas.openxmlformats.org/package/2006/relationships"
        part("_rels/.rels", """<Relationships xmlns="$relNamespace"><Relationship Id="rId1" Type="$relationship/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
        part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="$relNamespace"><Relationship Id="rId1" Type="$relationship/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
        part("xl/workbook.xml", """<workbook xmlns="$workbookNamespace" xmlns:r="$relationship"><sheets><sheet name="收费记录" sheetId="1" r:id="rId1"/></sheets></workbook>""")
        zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
        val xml = XMLOutputFactory.newFactory().createXMLStreamWriter(zip, "UTF-8")
        xml.writeStartDocument("UTF-8", "1.0")
        xml.writeStartElement("worksheet")
        xml.writeDefaultNamespace(workbookNamespace)
        xml.writeStartElement("sheetData")
        fun row(cells: List<Any?>) {
            xml.writeStartElement("row")
            cells.forEach { cell ->
                xml.writeStartElement("c")
                if (cell is BigDecimal) {
                    xml.writeStartElement("v")
                    xml.writeCharacters(cell.toPlainString())
                    xml.writeEndElement()
                } else {
                    xml.writeAttribute("t", "inlineStr")
                    xml.writeStartElement("is")
                    xml.writeStartElement("t")
                    xml.writeCharacters(cell?.toString()?.filter { it >= ' ' || it == '\n' || it == '\r' || it == '\t' }.orEmpty())
                    xml.writeEndElement()
                    xml.writeEndElement()
                }
                xml.writeEndElement()
            }
            xml.writeEndElement()
        }
        row(listOf("单号", "业务日期", "学籍号", "学生", "新生登记号", "收款时称呼", "当时班级", "类型", "整单金额（元）", "实收（元）", "实退（元）",
            "内部变动（元）", "收付渠道", "经办人", "状态"))
        selected.rows.forEach { source ->
            val doc = context.store.read<com.kmpc.billing.application.Document>(source)
            fun cents(value: Long) = BigDecimal.valueOf(value, 2)
            row(listOf("SF${source.id}", doc.businessDate, doc.student?.studentNo, doc.student?.name, doc.admission?.id,
                doc.admission?.nicknameAtReceipt, doc.student?.clazzName,
                doc.kind, cents(doc.amountCents), cents(doc.receivedCents), cents(doc.refundedCents), cents(doc.internalCents),
                doc.channels.joinToString("、") { "${it.name} ${cents(it.amountCents)}" }, doc.operatorName, doc.status))
        }
        xml.writeEndElement()
        xml.writeEndElement()
        xml.writeEndDocument()
        xml.flush()
        zip.closeEntry()
    }
    return content.toByteArray()
}
