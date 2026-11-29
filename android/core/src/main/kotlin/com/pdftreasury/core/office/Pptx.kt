package com.pdftreasury.core.office

import com.pdftreasury.core.office.Ooxml.A
import com.pdftreasury.core.office.Ooxml.P
import com.pdftreasury.core.office.Ooxml.R
import com.pdftreasury.core.office.Ooxml.all
import com.pdftreasury.core.office.Ooxml.attr
import com.pdftreasury.core.office.Ooxml.elements
import com.pdftreasury.core.office.Ooxml.esc
import com.pdftreasury.core.office.Ooxml.kid
import com.pdftreasury.core.office.Ooxml.kids
import org.w3c.dom.Element
import java.io.File

/** PowerPoint (.pptx): read slides into blocks; write picture-per-slide decks. */
object Pptx {

    /** Slide part paths in presentation order. */
    fun slidePaths(zip: Map<String, ByteArray>): List<String> {
        val pres = Ooxml.parse(zip["ppt/presentation.xml"] ?: error("Not a PowerPoint file")).documentElement
        val rels = Ooxml.rels(zip, "ppt/presentation.xml")
        return pres.kid(P, "sldIdLst")?.kids(P, "sldId")?.mapNotNull { rels[it.attr(R, "id")] } ?: emptyList()
    }

    private fun paraRuns(p: Element): List<Run> =
        Docx.merge(p.kids(A, "r").map { r ->
            val pr = r.kid(A, "rPr")
            Run(r.kid(A, "t")?.textContent ?: "", bold = pr?.getAttribute("b") == "1", italic = pr?.getAttribute("i") == "1")
        } + p.kids(A, "br").map { Run("\n") })

    fun read(file: File, report: Report? = null): Doc {
        val zip = Ooxml.readZip(file)
        val blocks = mutableListOf<Block>()
        var pics = 0; var charts = 0
        slidePaths(zip).forEachIndexed { i, path ->
            val root = Ooxml.parse(zip[path] ?: return@forEachIndexed).documentElement
            val rels = Ooxml.rels(zip, path)
            val spTree = root.kid(P, "cSld")?.kid(P, "spTree") ?: return@forEachIndexed
            var title = ""
            val body = mutableListOf<Block>()
            fun walk(parent: Element) {
                for (sh in parent.elements()) when (sh.localName) {
                    "grpSp" -> walk(sh)
                    "sp" -> {
                        val ph = sh.kid(P, "nvSpPr")?.kid(P, "nvPr")?.kid(P, "ph")?.getAttribute("type") ?: ""
                        val tx = sh.kid(P, "txBody") ?: continue
                        val paras = tx.kids(A, "p").map { paraRuns(it) }.filter { rs -> rs.any { it.text.isNotBlank() } }
                        if (ph == "title" || ph == "ctrTitle") { title = paras.joinToString(" ") { rs -> rs.joinToString("") { it.text } }; continue }
                        paras.forEach { body += Para(it) }
                    }
                    "graphicFrame" -> {
                        val tbl = sh.all(A, "tbl").firstOrNull()
                        if (tbl != null) {
                            body += Table(tbl.kids(A, "tr").map { tr ->
                                tr.kids(A, "tc").map { tc -> Cell(tc.all(A, "p").flatMap { paraRuns(it) }) }
                            })
                        } else if (sh.all("http://schemas.openxmlformats.org/drawingml/2006/chart", "chart").isNotEmpty()) charts++
                    }
                    "pic" -> {
                        val id = sh.all(A, "blip").firstOrNull()?.attr(R, "embed")
                        val target = id?.let { rels[it] }
                        val bytes = target?.let { zip[it] }
                        if (bytes != null) { body += Picture(bytes, target.substringAfterLast('.').lowercase(), 0, 0); pics++ }
                    }
                }
            }
            walk(spTree)
            blocks += Heading(1, listOf(Run("Slide ${i + 1}" + if (title.isNotBlank()) ": $title" else "")))
            blocks += body
            // speaker notes
            rels.values.firstOrNull { it.contains("notesSlide") }?.let { np ->
                val notes = zip[np]?.let { Ooxml.parse(it).documentElement.all(A, "p").map { p -> paraRuns(p).joinToString("") { it.text } } }
                    ?.filter { it.isNotBlank() && !it.matches(Regex("\\d+")) }
                if (!notes.isNullOrEmpty()) blocks += Para(listOf(Run("Notes: " + notes.joinToString(" "), italic = true)))
            }
        }
        report?.note("${blocks.count { it is Heading }} slide(s) → headings with their text" +
            (if (pics > 0) ", $pics picture(s)" else ""))
        report?.note("slide layout, backgrounds and animations are not kept")
        if (charts > 0) report?.note("$charts chart(s) not converted")
        return Doc(blocks)
    }

    /** One picture per slide, slide size = picture aspect (e.g. PDF pages). */
    fun writePictures(pages: List<Pair<ByteArray, Pair<Double, Double>>>, notes: List<String>, file: File) {
        require(pages.isNotEmpty())
        val (w0, h0) = pages[0].second                       // points
        val cx = (w0 * 12700).toLong(); val cy = (h0 * 12700).toLong()
        val e = linkedMapOf<String, ByteArray>()
        val sldIds = StringBuilder(); val presRels = StringBuilder(); val ct = StringBuilder()
        pages.forEachIndexed { i, (img, _) ->
            val n = i + 1
            e["ppt/media/page$n.jpg"] = img
            val note = notes.getOrNull(i)?.takeIf { it.isNotBlank() }
            e["ppt/slides/slide$n.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:sld xmlns:a="$A" xmlns:r="$R" xmlns:p="$P"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/><p:pic><p:nvPicPr><p:cNvPr id="2" name="Page $n"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rId2"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic></p:spTree></p:cSld></p:sld>""".toByteArray()
            e["ppt/slides/_rels/slide$n.xml.rels"] = ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/page$n.jpg"/>""" +
                (if (note != null) """<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide$n.xml"/>""" else "") + "</Relationships>").toByteArray()
            if (note != null) {
                e["ppt/notesSlides/notesSlide$n.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:notes xmlns:a="$A" xmlns:r="$R" xmlns:p="$P"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/><p:sp><p:nvSpPr><p:cNvPr id="2" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:p><a:r><a:t>${esc(note)}</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:notes>""".toByteArray()
                e["ppt/notesSlides/_rels/notesSlide$n.xml.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="../slides/slide$n.xml"/></Relationships>""".toByteArray()
                ct.append("""<Override PartName="/ppt/notesSlides/notesSlide$n.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>""")
            }
            sldIds.append("""<p:sldId id="${255 + n}" r:id="rIdS$n"/>""")
            presRels.append("""<Relationship Id="rIdS$n" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide$n.xml"/>""")
            ct.append("""<Override PartName="/ppt/slides/slide$n.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""")
        }
        e["ppt/presentation.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:presentation xmlns:a="$A" xmlns:r="$R" xmlns:p="$P"><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rIdM"/></p:sldMasterIdLst><p:sldIdLst>$sldIds</p:sldIdLst><p:sldSz cx="$cx" cy="$cy"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""".toByteArray()
        e["ppt/_rels/presentation.xml.rels"] = ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rIdM" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/><Relationship Id="rIdT" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="theme/theme1.xml"/>$presRels</Relationships>""").toByteArray()
        e["ppt/slideMasters/slideMaster1.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:sldMaster xmlns:a="$A" xmlns:r="$R" xmlns:p="$P"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld><p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/><p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst></p:sldMaster>""".toByteArray()
        e["ppt/slideMasters/_rels/slideMaster1.xml.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/></Relationships>""".toByteArray()
        e["ppt/slideLayouts/slideLayout1.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><p:sldLayout xmlns:a="$A" xmlns:r="$R" xmlns:p="$P" type="blank"><p:cSld name="Blank"><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld></p:sldLayout>""".toByteArray()
        e["ppt/slideLayouts/_rels/slideLayout1.xml.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/></Relationships>""".toByteArray()
        e["ppt/theme/theme1.xml"] = THEME.toByteArray()
        e["_rels/.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/></Relationships>""".toByteArray()
        e["[Content_Types].xml"] = ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/><Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/><Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/><Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>$ct</Types>""").toByteArray()
        Ooxml.writeZip(e, file)
    }

    private val THEME = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><a:theme xmlns:a="$A" name="Office"><a:themeElements><a:clrScheme name="Office"><a:dk1><a:sysClr val="windowText" lastClr="000000"/></a:dk1><a:lt1><a:sysClr val="window" lastClr="FFFFFF"/></a:lt1><a:dk2><a:srgbClr val="1F497D"/></a:dk2><a:lt2><a:srgbClr val="EEECE1"/></a:lt2><a:accent1><a:srgbClr val="4F81BD"/></a:accent1><a:accent2><a:srgbClr val="C0504D"/></a:accent2><a:accent3><a:srgbClr val="9BBB59"/></a:accent3><a:accent4><a:srgbClr val="8064A2"/></a:accent4><a:accent5><a:srgbClr val="4BACC6"/></a:accent5><a:accent6><a:srgbClr val="F79646"/></a:accent6><a:hlink><a:srgbClr val="0000FF"/></a:hlink><a:folHlink><a:srgbClr val="800080"/></a:folHlink></a:clrScheme><a:fontScheme name="Office"><a:majorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont><a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont></a:fontScheme><a:fmtScheme name="Office"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w="9525"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="25400"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="38100"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""
}
