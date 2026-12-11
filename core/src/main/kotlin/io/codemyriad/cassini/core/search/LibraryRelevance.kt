package io.codemyriad.cassini.core.search

import java.util.Base64

/** Library display calibration for embeddinggemma-2-text-int8 (89cef045), r2, 256 signed codes. */
object LibraryRelevance {
    private const val MIN_COSINE = 0.68
    private const val MARGIN = 0.035

    /** Compare each side to neutral texts encoded with the opposite retrieval prompt. */
    fun minimumForQuery(query: ByteArray): Double =
        maxOf(MIN_COSINE, passageControls.maxOf { EmbeddingRecipe.cosine(query, it) } + MARGIN)

    fun accepts(score: Double, minimum: Double, passages: ByteArray, offset: Int, norm: Int): Boolean =
        score >= minimum && queryControls.all { score >= EmbeddingRecipe.cosine(it, passages, offset, norm) + MARGIN }

    // EmbeddingRecipe.inputIds, sentence_embedding, then EmbeddingRecipe.quantize, stored as Base64.
    private val passageControls = listOf(
        // This is an example sentence.
        "+P0D8PoBBgID1fMC+BMMABX5Cfrx/QAB7AP+/QRK9fwB/B0ABAMGAQAQ+wMGDPAABAgD/QD9DQUHAvv/Bf0LBwUEE/b+BQQE/xYD" +
            "5OoAAgPyAQ0DCvX7A/MDBv4EAAIABvwBEfz/CPQG+Pv7AvwEi+/3+H8QAA4J+BsI+PQPDf4B+PkFDwv++Af7JfL4Bf4B8QsJ7wfq" +
            "9wr0+v32Ew0KBwHzABMAAwMFBAQCCPr9BgIECAsICgQD+v0CAffx/QT8DOf6Ax8HAwQC/g4H6AX1Af4BEgEABgMGBi7w+wT0DQH2" +
            "9xgM+BD9Dgv7FxTuCfkQ7v79CAn9+g4NAwT9Cv30AA==",
        // Questa è una frase di esempio.
        "8fQJ7v8LCQIB1vUJ8hAU+xz5CwDy/f4L8Ar/+gFM9/n9/BQFBAMI+AgO+wwEEe8GAAUL8/kIAv3/AQECBvoGCwUEFPz4+QYLDyH/" +
            "9PD9AQjs8Av5DfD3Au0MBwgE+wD9+f/8FAT6Cf76/Pv+/wIBlPIH938V/AoI9iEU9/IMDP4BB/0JEQMJ+QL1JOsBCAQC8xEF6Rfq" +
            "/v3n+Pb9FxQDAg74AQ39/wf5CwIACv4HDQABARAFDQX9+wP+CfT5/gACBO38Aw4EAgwF/Q0D6AD59/7/Gf3+DgkMByz2/AXpBgUA" +
            "/xkQ+Q8BDhH5EQLnC/8N8wACCQX//hULBQcHCP74+A==",
        // Hier steht ein allgemeiner Beispielsatz.
        "9/IO9gAIBgQI3PgI9goR8xT4BvsDBAAG9Qj++AVK+/74ARkABAcIBA4N9Qn+DfT9BQcM/PkBBA4HAvsIEfcBAvoKE/ny+Q36DRMF" +
            "6/MBDgX4/Qj89vj2AvL9BwkDCAfw9/cNFAAECv3+AvX79AUBjPQG/38K8g8H/Bz+BPUJFQjyAgv4DAUHAAfsJfH3CgwA6w4C8Afq" +
            "+AXtAfn9DA0JAP79Agj6+vsD+AEIAwACBAkFBxcTCQQK8AUC9/ry/QkF/+X0+hICAgUH9wsF5wX6Bvz6EfgDAwER/yfx8fzrBPoH" +
            "/xEV8Qz8/Qr0HR3vCAQW7QkEDQT+BBIHEQT1C/4B/Q==",
        // これは普通の文章です。
        "+/L//fkLCAIB0v4F9woO+Rb0AP8C+fEP6fv+9Qg/7ff1+w76+/gN+g4C/hT/FfH99wcG5+UHBwMFAgD/BQESDfwQHPv8/f79FSD7" +
            "5eUADAjtAP/zCvQGCPQHCwD+Af/4B/sFFv76AfUDB/P4/gkFj+YE/X/09gMLCRUUAvkUFgH3CQr9D/4A+wf2HPn+BwT+6A0K6A/2" +
            "AAb1+/gFDQgP/AQDAgb6/f/9BQX7DPkMD/sD/QwCC/gD+AP7+u36/PsEDuj2BBME+QULAAX26AL3/gcBEPcPGf4MBBz5/Af6CfkB" +
            "/B8Z9BQDBQj6CBH0Bg0K8gMDAwj29R0ZCPz+BQD/+w==",
    ).map(Base64.getDecoder()::decode)

    private val queryControls = listOf(
        // general information
        "ARAD8fsJCAEFzvjz8vQA8QYFD/sS/QMa9QAG/fU8+AP9+RL9/AkHDBH8/wj9AP35EAkK/v/3BQsHEgcFCf3xBf8CAfv99xMDAwD3" +
            "4+0GCf7v/AAE/Qj8CvH6CwrwBQjy7vIJCAIFEgQAAgH7AgcKlPQRBn/2+g8E/hH+BPYDFQPzDhkGCgUMBfjzGg/2/gD/6w7z6QPz" +
            "8QMEDfX4BgUIAOwI/wcA+P4R//8B+e8GBQvx9A8TAQMG9QgQ7f/xBQAB9ujn9RX8/PrvC/n67QIECAj1HAD7+PoGBh8G9Q71CvkN" +
            "BRcW/hb99vz0FAn2AgUB7QX59f4BAwwMAg7m+gED/Q==",
        // informazioni generali
        "/AMJ6QUHEf4Bzfn69/YI6A0NDf0LA/8f+wYE7vdEAgL58A7++QIK/wry+gr//foBFwMS/vsJAwUCEQ4LEfryAf4EAvr5+hMWFAT+" +
            "7PEIAwDm7gUD/gb39+z9BwnvAwfy7/MNCg0IFg37/vz9CgIPigIbAX/++w8D8xr7/vcBHgP6Ex3/BfgSC/TnIAD5/QgA7BPw6R71" +
            "8fMBDPb5CggM+fQL/wUC+gEFBQUD9vYIAgf08xQTBgcA/g0W9ADyCAUA9PPs9wX49wT6B/b76vX9CATzFP789gMEBR4J8wX3AP8O" +
            "CBgQAhkB9/78HQDm/wIB8Qn0+QEBBwwBAxHr9gb/7Q==",
        // allgemeines Beispiel
        "AfgK5P0IBAAN3/4B/wwQ8w8CCfsCCQUQ8wwA7/pFAQH4/hj/AAoKBAkD+g0ECPL7CAMRBP4FBwwIC/8LC/oA/voJCQT58hQACwwI" +
            "8vUKEArv/gP/9Qj0/vIBDQv7Dgvt7/kJDvwLBgj6+/oC8QQHj/MEBH8B8goN9RT9Du0JHQbxBAv6B/kCAQvpH/v9/ggG8hH98wXw" +
            "8gXxB/3+DgsD//wA/gP++AMFAP0L+/j7Agz/BhcN/AQI9QQJ8vbr8hAF/vPz/w0JAQkBAv0H8wQABfsBFv0A9gESDCX57QDrAvf+" +
            "+hYa7An9+APxFxv1BgIY7Qj8AgP/BBEIFwzs+wEE+g==",
        // 普通の例文
        "AfUA6/gGCf4L3gIU+ggd+BH9Afj9APENAf8B9gZH8wDz9gcDBP4F9QwA8hD7Dvb++gUE9+cPCQz/APn9+wEGCPoOG/8E9A0NGRgD" +
            "5/AMFBXlB/n1A/0LBfgHEQT9B//u9/wCFAUDAgb69PAI+QQFlOn//X8D8gAICBEWBP4THvn5Cg37CAD8BQvzIvoE+xH+7goC7Bnu" +
            "+wsA+/YGBRIJ/AIOAAgE/gcD/vz9A/MOEPwCARP9//r97gEG8+zy9Q75AvDxAhQF/wsJ///68v/vDPwAFPcKD/ETBCYB+QL0DPvu" +
            "+yEY6gvu/Af3FRjzBQgJ8gD9Bgn99gslEPr1+Pv8+Q==",
    ).map(Base64.getDecoder()::decode)
}
