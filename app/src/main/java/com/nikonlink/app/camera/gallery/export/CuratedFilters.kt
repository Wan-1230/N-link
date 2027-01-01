package com.nikonlink.app.camera.gallery.export

import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * 内置滤镜规范 2.21 内置的 50 个风格滤镜（CuratedNp3FilterDefinition）。
 *
 * 每条定义取自样本解析 `defpackage/C0146Cv` 与 `AbstractC0198Dv.a`：6 个影调/饱和度整数、
 * 8 段色彩混合器的 24 字节、可选的 257 点亮度曲线（u16 大端）。
 * 滤镜 id 与 `C2028f1` 的构造一致：`sha256(sourceSha256 + "|np3-srgb-v1")`。
 */
class CuratedFilter internal constructor(
    val id: String,
    val name: String,
    val sourceSha256: String,
    /** 对比度 -100..100（仅在没有独立曲线时参与构建影调曲线） */
    val contrast: Int,
    val highlights: Int,
    val shadows: Int,
    val whites: Int,
    val blacks: Int,
    /** 饱和度 -100..100 */
    val saturation: Int,
    colorMixerBase64: String,
    toneCurveBase64: String?
) {
    /** 8 个色相段的中心（度），顺序与 [hue]/[chroma]/[brightness] 一致。 */
    val hue: IntArray
    val chroma: IntArray
    val brightness: IntArray

    /** 257 点亮度曲线（0..32767）；null = 该滤镜改用 [contrast]..[blacks] 合成影调。 */
    val toneCurve: IntArray?

    init {
        val mixer = Base64.getDecoder().decode(colorMixerBase64)
        require(mixer.size == 24) { "Invalid color mixer: ${mixer.size}" }
        hue = IntArray(8) { (mixer[it * 3].toInt() and 0xFF) - 128 }
        chroma = IntArray(8) { (mixer[it * 3 + 1].toInt() and 0xFF) - 128 }
        brightness = IntArray(8) { (mixer[it * 3 + 2].toInt() and 0xFF) - 128 }
        toneCurve = toneCurveBase64?.let { encoded ->
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size == 514) { "Invalid tone curve: ${bytes.size}" }
            IntArray(257) { i ->
                ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
            }
        }
    }
}

object CuratedFilters {
    private const val ID_SALT = "|np3-srgb-v1"

    private class Raw(
        val sourceSha256: String,
        val name: String,
        val contrast: Int,
        val highlights: Int,
        val shadows: Int,
        val whites: Int,
        val blacks: Int,
        val saturation: Int,
        val colorMixer: String,
        val toneCurve: String?
    )

    private val RAW = listOf(
        Raw(
            "0d277cf79b6f91dbb70849a34a61d8fbc3a471838731267c3874d2c50061602d", "Forest Verdure",
            0, 0, 0, 0, 0, 75,
            "snGKgHGGXoh2wUlOgLddTmxYdliAimCA",
            "AAAAbADXAUMBsAIeAowC+wNsA94EUQTHBT4FuAY0BrIHNAe4CD8IyQlXCegKfQsWC7MMVAz4DZ8OSg74D6kQXBESEcoShRNCFAEUwhWEFkgXDRfUGJwZZBotGvcbwhyMHVceIx7vH7sghyFUIiEi7iO7JIglViYjJvEnvyiNKVoqKCr2K8QskS1eLiwu+S/GMJIxXzIrMvczwjSONVg2IzbtN7c4gDlJOhE62TugPGc9LT3zPrg/fEBAQQNBxkKIQ0lECUTJRYhGR0cER8FIfUk4SfJKq0tjTBtM0U2HTjtO7k+gUFFRAVGwUl1TClO1VF5VBlWtVlNW91eZWDpY2ll4WhRar1tIW99cdV0JXZteK166X0Zf0WBaYOFhZmHpYmli6GNlY99kWGTOZUJls2YiZo9m+mdiZ8hoLGiNaOtpR2mhafhqTWqgavFrQGuNa9hsImxpbK9s8201bXZttm30bjBubG6mbt9vF29Ob4RvuW/ucCFwVHCGcLhw6XEZcUpxeXGpcdhyCHI3cmZylXLEcvRzJHNTc4RztXPmdBh0SnR9dLF05XUadVB1h3W+dfZ2LnZndqF223cVd1F3jHfIeAV4QniAeL54/Xk8eXt5u3n7ejt6fHq9ev57QHuCe8R8B3xKfIx80H0TfVZ9mn3efiJ+Zn6qfu5/Mn92f7t//w=="
        ),
        Raw(
            "b08c70e745d56244c22e9fca35a8aa6abf0671ff906fcb1c7caead60e1c5eeb8", "Dusk Ember",
            34, -50, -40, 0, -7, 19,
            "RICAVICAPYCAtYCAgICAd3ZqpICAgICA",
            null
        ),
        Raw(
            "bec5204ff213c929a0d8f4aaf3cbef535d3178f7f106ab879ce3f4c02f593646", "Bleached Silver",
            40, -20, -55, 0, -10, -50,
            "gn5xjH53hH56iHFkgntxdHR2fm+AiHR2",
            null
        ),
        Raw(
            "76aa1920d0f4569431d541dc02a3559c03aa588a55262a40459d5bb0036e45ef", "Blue Hour",
            10, -10, -20, 0, 0, 20,
            "gICAgICAno+KgICAgICAgICAgI+AgICA",
            null
        ),
        Raw(
            "33c925bdda847ecfd77e2aecb4765fb7a9ded77e67b77477ffb310335ed2ac92", "Blue Memory",
            0, 0, 0, 0, 0, 0,
            "fpyAgICAYYCALYCAsF2AeqaAgICAgICA",
            "CooKqgrKCuoLCgsqC0oLawuMC60LzwvxDBQMNwxbDH8MpAzKDPENGA1BDWoNlA2/DewOGQ5HDncOqA7aDw0PQg95D7AP6RAkEGEQnxDeESARYxGoEe8SNxKCEs8THRNuE8EUFhRuFMgVJBWCFeMWRhasFxQXfxfsGFwYzxlEGbsaNRqxGzAbsBwyHLcdPR3FHk8e2x9oH/cghyEZIawiQCLWI20kBSSdJTcl0iZuJwonpyhFKOMpgSogKsArXyv/LJ8tPy3fLn8vHy+/MF4w/TGcMjoy2DN1NBE0rDVHNeE2ejcSN6g4PjjSOWU59zqHOxY7ozwvPLo9Qz3LPlI+1z9cP99AYUDiQWJB4EJeQttDV0PSRExExUU+RbZGLUajRxhHjUgCSHVI6UlbSc1KP0qwSyFLkkwCTHJM4k1RTcBOL06eTw1PfE/rUFlQyFE3UaZSFVKEUvNTY1PTVENUs1UkVZVWB1Z5VutXXlfSWEZYu1kwWaZaHVqVWw1bhlwAXHtc9l1zXfBebl7tX21f7mBvYPFhdGH4Yn1jAmOIZA5klWUdZaZmL2a5Z0NnzmhaaOZpc2oAao5rHGurbDpsym1abetufG8Ob59wMnDEcVdx63J+cxJzp3Q7dNB1ZXX7dpB3Jne8eFJ46XmAehZ6rXtEe9t8cn0KfaF+OX7Qf2d//w=="
        ),
        Raw(
            "dee50954ceed7af5bc331141da2693485592109f7c857994f30c0112fd2cd95e", "British Mono",
            3, -20, 31, -34, -10, -98,
            "YTtxgGCAgUZwgICAgICAgICAgICAgICA",
            null
        ),
        Raw(
            "c58ef768566c295700edf11daf9dec02c237e4ae0be874bbe32403256082fa20", "Love Glow",
            0, 0, 0, 0, 0, 30,
            "gICAgHuPinmElZWUgICAZoCJgICAioSA",
            "AAABCwISAxgEHAUfBiAHIQggCR0KGQsUDAwNAw34DusP2xDKEbUSnhOFFGgVSRYmFwEX2hivGYIaUxshG+0cth18HkEfAx/DIIAhPCH1IqwjYSQUJMYldSYjJs4neCggKMcpbCoPKrArUCvvLIwtKC3DLlwu9C+KMCAwtDFHMdoyazL7M4o0GTSmNTM1vzZLNtU3XzfpOHE4+jmCOgk6kDsXO508IjynPSw9sD4zPrY/OT+7QDxAvUE9QbxCO0K6QzdDtUQxRK1FKEWjRh1GlkcPR4dH/kh0SOpJX0nUSkdKukssS55MDkx+TO1NW03ITjVOoU8MT3ZP31BHUK9RFVF7UeBSRFKnUwlTalPKVCpUiFTlVUJVnVX3VlFWqVcAV1dXrFgAWFNYplj3WUdZllnjWjBafFrGWw9bWFufW+RcKVxtXK9c8F0wXW9drF3pXiReXl6WXs5fBV86X29fo1/XYAlgPGBuYJ9g0GEBYTJhYmGTYcRh9WImYldiiWK7Yu5jIWNVY4pjwGP2ZC5kZmSgZNtlF2VVZZRl1GYWZlpmn2bnZzBne2fIaBdoaWi9aRNpa2nGaiRqhGrna01rtWwhbI9tAW12be5uam7ob2tv8XB6cQdxmHItcsZzYnQCdKZ1THX2dqJ3UHgBeLV5anogetl7k3xOfQp9xn6Ef0F//w=="
        ),
        Raw(
            "6dbdc3cad35d785215359e452a0e192cafd3c6693cbb98bc640d76c772837981", "Calm Breeze",
            18, 31, -20, -27, 5, 7,
            "gICAgICAfIGAgICAgICAgICAgICAgICA",
            null
        ),
        Raw(
            "c3aa853ed066c5dfca2ac2450e8176442026e42b913014d41183fe9bd37dd1cd", "Cinema Blue",
            0, 0, 0, 0, 0, -5,
            "nHKegICAgJ2AgEyAlM6AgOSQgICAgICA",
            "BoYGhgaGBoYGoga+BtoG9gcTBy8HTQdqB4gHpwfHB+cICAgpCEwIcAiUCLoI4QkJCTMJXQmKCbcJ5woYCkoKfwq1Cu0LJwtjC6EL4QwkDGgMrwz5DUUNkw3kDjgOjg7oD0QPoxAFEGoQ0hE9EawSHhKTEwwTiBQHFIsVEhWdFiwWvhdVF+8YjhkxGdcagRsvG+EclR1OHgkexx+IIEshEiHbIqYjcyRCJRQl5ya8J5MoailEKh4q+ivWLLMtkS5wL08wLjENMe0yzDOrNIo1aDZGNyM3/zjaObQ6jTtkPDo9Dz3hPrI/gEBNQRhB4UKoQ21EMETxRbBGbkcpR+JImklQSgNKtUtlTBNMv01pThFOuE9cT/9QoFE+UdtSdlMPU6ZUPFTPVWFV8FZ+VwpXlFgcWKNZJ1mqWipaqVsmW6FcGlySXQdde13tXl1ey184X6JgC2BzYNhhPGGfYf9iX2K8Yxhjc2PMZCNkeWTOZSFlc2XDZhJmYGasZvhnQWeKZ9FoF2hcaKBo42kkaWVppGniah9qXGqXatFrCmtDa3prsWvmbBtsT2yCbLVs5m0XbUdtd22lbdRuAW4ublpuhm6xbtxvBm8vb1lvgW+qb9Fv+XAgcEdwbXCTcLlw33EEcSpxT3F0cZhxvXHhcgZyKnJOcnJycnJycnJycnJycnJycg=="
        ),
        Raw(
            "6586bf9e061a9db3104da36dab3a659ed255f3227cf2b8b32a897f3ca842d46d", "Cinematic Dusk",
            0, 0, 0, 0, 0, 0,
            "gICAgICAgICAgICAgICAgICAgICAgICA",
            "CYkJugnqChsKSwp8Cq0K3gsQC0ELcwulC9gMCww/DHMMpwzcDRINSA1/DbYN7w4oDmEOnA7YDxQPUQ+PD84QDxBQEJIQ1hEaEWARpxHvEjkShBLQEx4TbRO9FA8UYxS4FQ8VZxXBFh0WehbZFzoXnRgCGGgY0Rk7GacaFRqEGvYbaRvdHFQcyx1FHcAePB66HzkfuSA7IL4hQiHIIk8i1yNgI+okdSUBJY4mHCarJzsnzChdKO8pgioWKqorPyvVLGstAS2YLjAuyC9gL/kwkjErMcUyXzL4M5M0LTTHNWE1+zaWNzA3yjhkOP45lzowOsk7Yjv6PJI9Kj3BPlg+7j+DQBhArEFAQdNCZUL3Q4dEF0SmRTRFwkZPRttHZkfwSHpJA0mMShRKm0siS6hMLUyyTTZNuk49TsBPQk/EUEVQxlFGUcZSRlLFU0NTwlRAVL1VO1W4VjVWsVctV6lYJVigWRxZl1oSWo1bB1uCW/xcd1zxXWtd5V5fXtlfU1/NYEdgwWE7YbZiMGKqYyVjn2QaZJVlEGWLZgdmg2b+Z3tn92h0aPBpbWnramhq5mtka+JsYGzfbV1t3G5bbtpvWW/ZcFlw2HFYcdhyWHLZc1lz2nRbdNt1XHXddl524Hdhd+J4ZHjleWd56Hpqeux7bnvvfHF88311ffd+eX77f31//w=="
        ),
        Raw(
            "45bec08a572f5da2383b87dc33ced39b92a6c66652a7ea9f2e51a91e7ca7adc0", "Clear Portrait",
            0, 0, 0, 0, 0, 13,
            "hoCAhYCQgICIgG6AgICAgICAgICAgICA",
            "AYEBuwHxAiYCWgKOAsIC9wMsA2EDmAPPBAcEQQR7BLgE9gU1BXcFugYABkgGkgbeBy4HgAfVCCwIhwjmCUcJrAoUCoEK8QtlC90MWAzXDVoN4Q5qDvcPiBAbELERShHmEoUTJhPKFHAVGRXDFnAXHxfQGIIZNhnsGqMbXBwWHNEdjh5LHwkfySCIIUkiCiLLI40kTyURJdQmlydaKB4o4SmlKmkrLSvxLLUteS49LwEvxTCJMUwyEDLTM5Y0WTUcNd42oDdiOCM45DmkOmQ7IzviPKE9Xj4cPtg/lEBPQQpBw0J8QzRD7ESiRVhGDEbAR3NIJUjVSYVKNErhS41MOEziTYtOM07ZT35QIVDDUWRSA1KhUz5T2VRyVQpVoFY1VshXWlfqWHlZB1mTWh1aplsuW7RcOVy9XT9dwF5AXr5fO1+3YDJgq2EjYZpiD2KDYvdjaWPaZElkuGUlZZJl/WZnZtBnOGefaAVoamjOaTFpk2n0alRqs2sSa29ry2wnbIJs3G01bY1t5G47bpBu5W86b41v4HAycINw1HEkcXNxwnIPcl1yqnL2c0FzjHPWdCB0anSydPt1QnWKddB2F3ZddqJ253csd3B3tHf4eDt4fXjAeQJ5RHmGecd6CHpJeol6ynsKe0p7invJfAl8SHyHfMZ9BX1EfYN9wn4Afj9+fg=="
        ),
        Raw(
            "3dd20e9529471c8c1e5e51e8284e2d7ded0b99d72b700b82eab7bfbb3972e017", "Cozy Autumn",
            -15, -48, 48, -31, -17, -2,
            "gIiAgICAgICAgICAgICAgICAgICAgICA",
            null
        ),
        Raw(
            "e3b23a2ec3225d3bc85703b6530890b27c8ee62085e7802898bf67b4d4eeeb44", "Dawn Hues",
            -23, -29, 19, 29, -17, 8,
            "gJSJdpSKhZSKhWx2qFh2gFh2gFiAgFiA",
            null
        ),
        Raw(
            "e4d8bc83e450d25d54db2aaa36b4067d03441fa1440a77829570efee7a3d6504", "Darkroom Film",
            0, -50, -57, 0, 8, -5,
            "gIBqgHZ7e2x2gXZ0g2xtgGxfe3BfgHRi",
            null
        ),
        Raw(
            "e6f26d84a5ba02fd21efd1e5238808325dfb6aba9e2606e3a55c6068a4594a12", "Fern Shade",
            0, 0, 0, 0, 0, 0,
            "gICAgHqAgGt2i2dufICAeIlxgGKAgGKA",
            "AAAAJABHAGsAjwCzANgA/QEjAUkBcAGXAb8B6QITAj4CagKXAsUC9QMmA1kDjQPCA/kEMgRtBKkE6AUoBWsFrwX2Bj8GigbYBygHewfRCCkIgwjhCUAJowoHCm8K2AtEC7MMJAyXDQ0NhA3/DnsO+g97D/4QgxEKEZQSHxKtEz0TzhRiFPgVjxYpFsUXYhgBGKIZRRnqGpAbOBviHI4dOh3pHpkfSh/8ILAhZSIbItIjiiRDJP0ltyZzJy8n7CipKWcqJSrkK6MsYi0hLeEuoS9gMCAw4DGfMl4zHTPcNJo1WDYVNtI3jjhKOQQ5vjp3Oy875jycPVE+BT63P2hAGEDGQXNCH0LKQ3NEGkTARWVGCUasR01H7EiLSShJxEpfSvlLkUwoTL5NUk3mTnhPCU+ZUChQtVFCUc1SV1LgU2hT71R0VPlVfVX/VoFXAVeAV/5YfFj4WXNZ7VpnWt9bVlvMXEJctl0pXZxeDl5+Xu5fXV/LYDhgpGEQYXph5GJNYrVjHGODY+lkTmSyZRZleWXbZj1mnmb+Z11nvGgaaHho1WkyaY5p6WpEap5q+GtRa6psAmxabLFtCG1ebbRuCm5fbrRvCG9cb7BwA3BWcKlw+3FNcZ9x8HJCcpNy43M0c4Rz1HQkdHR0xHUTdWN1snYBdlB2n3budz13i3faeCl4eA=="
        ),
        Raw(
            "a5842375eec8f432b6992dd0d52b42d279b6fecfc27ce1a29772b46cb5cce0a1", "Classic Film",
            0, 0, 0, 0, 0, 20,
            "in6OinuPZYWecViAfE6KU2JngFiPlF2F",
            "AoICggKCAoICggKCAoICggKCAoICggKCAoIC8gNNA6AD7QQ2BH0EwwUGBUkFiwXMBg4GTwaRBtMHFQdYB50H4ggoCHAIuQkECVAJnwnvCkEKlgrtC0YLogwADGIMxg0sDZUOAQ5vDuAPUg/IED8QuRE0EbISMhK0EzcTvRREFM0VWBXkFnIXAReSGCQYuBlMGeIaeRsSG6scRhzhHX4eHB67H1sf+yCdIUAh4yKIIy0j0yR6JSIlyiZ0Jx0nyChzKR8pzCp5KyYr1CyDLTIt4i6SL0Iv8zCkMVYyBzK6M2w0HjTRNYQ2NzbqN504UTkEObc6azseO9E8hD03Peo+nT9QQAJAtEFmQhdCyUN6RCpE2kWKRjlG6EeWSENI8UmdSklK9EufTElM8k2aTkJO6U+PUDRQ2VF8Uh9SwFNhVABUn1U8VdlWdFcOV6dYP1jVWWtZ/1qRWyNbs1xCXM9dW13lXm5e9V97X/9ggmEDYYNiAGJ8Yvdjb2PmZFtkzmU/Za9mHGaIZvJnWWe/aCJohGjjaUBpnGn1ak1qomr2a0hrmGvnbDRsf2zIbRBtVm2bbd9uIW5hbqFu328bb1dvkW/KcAJwOXBvcKRw2HELcT1xbnGfcc5x/XIrcllyhnKyct5zCXM0c15ziHOyc9t0BHQtdFZ0fnSndM901nTWdNZ01g=="
        ),
        Raw(
            "9baef65946f0abc5df742526278ba70f18d0892323e725528c12c273d54e69b5", "Golden Dusk",
            0, 0, 0, 0, 0, 12,
            "gICAgJBtT4eEHHudgICAgH9zgICAgICA",
            "AAAAeQDxAWoB4wJcAtQDTQPGBEAEuQUzBawGJgagBxoHlQgQCIsJBgmCCf4Kegr2C3ML8QxuDOwNaw3qDmkO6Q9qD+sQbBDuEXAR8xJ3EvsTgBQFFIsVEhWaFiIWqhc0F74YSRjVGWEZ7xp9GwwbmxwsHL0dTx3iHnYfCh+fIDUgyyFiIfoikiMrI8UkXyT5JZQmMCbMJ2goBiijKUEp3yp+Kx0rvSxdLP0tnS4+Lt8vgTAiMMQxZjIIMqszTTPwNJM1NjXZNnw3IDfDOGY5CjmtOlE69DuXPDo83T2BPiM+xj9pQAtArkFQQfJCk0M1Q9ZEd0UXRbdGV0b3R5ZINUjTSXFKD0qsS0lL5UyATRxNtk5QTupPg1AbULNRSlHgUnZTC1OfVDNUxlVYVepWelcKV5lYJ1i1WUFZzVpYWuFbalvyXHlc/12EXghei18NX45gDmCMYQphhmICYnxi9WNtY+RkWmTPZUNltmYoZplnCWd4Z+ZoU2i/aStplWn/amhq0Gs3a51sA2xnbMttLm2RbfJuU260bxNvcm/QcC5wi3DncUJxnXH4clJyq3MEc1xzs3QLdGF0t3UNdWJ1t3YLdl92s3cGd1l3q3f9eE94oHjxeUJ5knniejJ6gnrReyB7b3u+fAx8W3ypfPd9RX2TfeF+Ln58fsl/F39kf7J//w=="
        ),
        Raw(
            "34a35f27c7d7f51d97852c9cc2cc57cc68f4543ac0c2f302901e844979347631", "Soft Harmony",
            8, -27, 13, 9, -10, 10,
            "tIuQaJB6W4aIYIB7LYBtJoCAe4CAgICA",
            null
        ),
        Raw(
            "f4fd3141b1642e2ec734860d50e1a5cd5c9f52b881d9e33149ec7afa656a6991", "Urban Green",
            -12, -25, 26, -29, -4, 9,
            "h4B2d3CAjGyFuXqJfICAfXiAgHOFgICA",
            null
        ),
        Raw(
            "7c7fdcfe871c66e27166bb366bcde9aa29dc2e8fb803a15bf7ffc8c858f27c66", "Matte Blue",
            0, 0, 0, 0, 0, -6,
            "h3GEfXuUgXiJd3SYhXGAdHB8iX2Fg3yF",
            "FCsUKxQrFCsUQRRYFG8UhhSeFLUUzRTlFP0VFRUuFUcVYRV7FZYVsRXNFekWBhYjFkIWYRaBFqEWwxblFwgXLBdSF3gXnxfIF/EYHBhIGHUYoxjTGQQZNhlqGZ8Z1hoOGkgagxrAGv8bPxuBG8UcChxSHJsc5h0zHYMd1B4nHnwe0x8tH4kf5iBHIKkhDiF1Id4iSiK5IyojnSQTJIwlByWFJgYmiScPJ5goJCiyKUIp1SpqKwIrmyw2LNQtcy4ULrYvWi//MKYxTTH2MqAzSzP3NKQ1UTX/Nq03XDgLOLo5aToZOsg7dzwmPNQ9gj4vPtw/iEAzQN1Bh0IvQtZDe0QfRMJFZEYERqNHQUfdSHhJEkmrSkJK2EttTAFMlE0lTbVORE7ST19P6lB1UP5RhlINUpNTGFOcVB9UoVUiVaFWIFaeVxtXllgRWItZBFl8WfNaaVreW1Nbxlw5XKpdG12LXfpeaV7WX0Nfr2AaYIVg7mFXYb9iJ2KNYvNjWWO9ZCFkhGTnZUllqmYLZmtmymcpZ4hn5WhCaJ9o+2lXabJqDGpmasBrGWtxa8lsIWx4bM9tJm18bdFuJm57btBvJG93b8twHnBxcMNxFXFncblyCnJccqxy/XNOc55z7nQ+dI103XUsdXt1ynYZdmh2t3cGd1R3o3fxeD94jnjceSp5eQ=="
        ),
        Raw(
            "71ca9fe9d7afe6eab33094a521c3135bf4bf6d9ff66b2f2a1797517e17a0843f", "Moss Mood",
            6, 9, 12, 8, -17, 0,
            "gICAgYiBgJ3R32B9ppmAYliAgICAgICA",
            null
        ),
        Raw(
            "cd4001092f8f2d77c7e7f10ecaf79970eb79272fbbef6bd98bec98219e9504a6", "Green Shadows",
            50, -30, -30, -40, 10, -5,
            "gHZogIB2hahsgIVtgIqAgKNTgI+AgICA",
            null
        ),
        Raw(
            "1be54af9be2e0403524d16d1c64d02fe1832c0d4fde6ca30e0c83c4d9f32a301", "Soft Portrait",
            0, 0, 0, 0, 0, 0,
            "i3+GiICHgICIhHiAgICAcHmLgICAgICA",
            "BAQEOwRxBKgE3wUWBU4FhQW+BfYGLwZpBqMG3gcZB1YHkwfRCBAIUAiRCNMJFglbCaAJ5wowCnkKxQsSC2ALsAwCDFUMqg0BDVoNtA4RDm8Ozg8wD5MP+BBfEMgRMhGeEgwSfBLtE2AT1RRMFMUVPxW7FjkWuRc7F74YQxjKGVMZ3RpqGvgbiBwaHK0dQx3aHnMfDh+qIEkg6SGKIi4i0yN6JCIkyyV2JiMm0SeAKDEo4ymWKksrACu3LG8tKC3iLp0vWTAWMNQxkzJSMxMz1DSWNVg2HDbfN6Q4aTkvOfU6uzuCPEk9ET3ZPqE/aUAyQPtBxEKNQ1ZEH0ToRbFGekdDSAxI1EmdSmVLLUv0TLtNgk5ITw5P01CYUVxSIFLjU6VUZlUnVedWpldlWCJY31maWlVbDlvHXH5dNV3qXp1fUGABYLFhYGINYrljZGQMZLRlWmX+ZqFnQmfhaH5pGmm0akxq4mt3bAlsmW0obbRuPm7Gb0xv0HBRcNFxTXHIckBytnMpc5p0CXR1dN51RXWodgp2aHbEdx53dHfJeBt4ani3eQJ5SnmQedV6F3pWepR60HsKe0J7eXute+B8EXxBfG98m3zGfPB9GH0/fWR9iH2sfc59734Ofi1+S35ofoV+oH67ftV+7n8Hfx9/N39Of2V/fH+Sf6h/vn/Uf+l//w=="
        ),
        Raw(
            "e427f04afb57c5fa8301a596874d7fb8ac3af434a7c0b0d52c6ff3055ae2b992", "Natural Link",
            0, 0, 0, 0, 0, 18,
            "gICAgICAgICAgICAgICAdJOAgICAgICA",
            "AwMDPQN4A7MD7gQpBGUEogTfBR0FWwWbBdwGHQZhBqUG6wcyB3sHxggSCGAIsQkDCVgJrwoICmMKwgsiC4YL7AxWDMINMg2kDhoOkg8OD4wQDhCSERgRohIuErwTTRPgFHYVDhWpFkYW5BeFGCkYzhl1Gh4ayBt1HCMc0x2FHjge7R+kIFshFCHPIoojRyQFJMUlhSZGJwgnyyiPKVQqGirgK6Ysbi02Lf4uxy+QMFkxIzHtMrczgTRLNRU13zapN3M4PDkGOc86lztfPCc87j20Pno/P0AEQMdBikJMQwxDzESLRUhGBUbAR3lIMkjpSZ9KU0sFS7ZMZU0TTb9OaU8RT7hQXlEBUaNSRFLjU4BUHFS2VU9V5lZ8VxBXo1g0WMRZUlngWmta9Vt+XAZcjF0RXZReFl6XXxdflWASYI1hCGGBYflicGLmY1pjzmRAZLFlIWWPZf1mambVZ0BnqWgRaHlo32lFaalqDGpvatBrMWuQa+9sTWyqbQZtYW27bhVubm7Gbx1vc2/JcB1wcnDFcRdxaXG7cgtyW3KqcvlzR3OUc+F0LXR5dMR1DnVYdaJ163Yzdnt2wncJd1B3lnfceCF4ZniqeO55Mnl2ebl5+3o+eoB6wnsDe0V7hnvHfAh8SHyIfMh9CH1IfYh9x34HfkZ+hX7EfwN/Qn+Bf8B//w=="
        ),
        Raw(
            "6589fe70d5362bb0e2b5f21c7d82610d07f087b4600fd772efdf2329146ddef6", "Cyan Negative",
            0, 0, -70, 0, -15, 0,
            "lICFioB7dnt+o2JgqJlYdnF7hU6FvHGK",
            null
        ),
        Raw(
            "c35e458aa2673b8d1968497d5c18a03351f1d4cc1635b0b7d5fad7f54805ad42", "Red Cyan",
            0, 0, 0, 10, -15, 10,
            "YnF2j3t7ipmFWICFj3aPhXaZZ3uAdoCA",
            null
        ),
        Raw(
            "e5b262787ebfece2b216b5de95a5504cd771a1de57fe681531f3232fa9de4af3", "Teal Negative",
            -25, -10, -30, -5, 0, 20,
            "SXFsnnGUipSPXXueqHGjinFngIVinmd7",
            null
        ),
        Raw(
            "32184d99df35adeccb63d06d504c4e76a7830acf86710cbd0f1c108f3e3d35ab", "Lemon Negative",
            0, -10, -5, 10, -15, 10,
            "cWx7lHaUiqiUWICPmWyAinGKe4CAXXGA",
            null
        ),
        Raw(
            "c750bd30a6b411504251e687aef473fdcc664c9db638633fe9d9eb3ff4a341a3", "Amber Negative",
            -15, -10, -15, 10, -15, 10,
            "lF2Po3uUj62PTnt7lGeFimx7Z3GPcWd7",
            null
        ),
        Raw(
            "ec02d8e5c7df424e08bab9372750e6ed57a9461e85a62aaafbd92047079af42f", "Lime Negative",
            5, 0, 0, 10, -10, 10,
            "WGxirYWKireUXZmKgE57j3txcYWFcWd7",
            null
        ),
        Raw(
            "bd36bef9d4cea13ad0430b0ba39a98567622d1ae8e81b5b381f3855d0bbd0978", "Pastel Pink",
            0, 0, 0, 0, 0, 5,
            "jHZ2gH+AinuAgHaAhYCAe3uAdnZidnZh",
            "BoYGtQbjBxEHQAdvB54HzQf8CCwIXAiNCL4I8AkiCVUJiQm9CfIKKApeCpYKzgsIC0ILfgu6C/gMNwx3DLkM/A1ADYUNzA4VDl8Oqw74D0cPmA/qED4QlBDsEUYRohIAEmASwxMnE40T9RRfFMsVOBWoFhkWjBcBF3cX7xhpGOQZYBneGl4a3xthG+UcahzwHXgeAR6KHxUfoiAvIL0hTCHcIm0i/yOSJCYkuiVPJeUmeycSJ6ooQijbKXQqDiqoK0Mr3Sx5LRQtsC5MLugvhDAgML0xWTH1MpIzLjPKNGY1AjWdNjk21DduOAk4ozk8OdU6bjsGO508NDzKPV899D6IPxs/rkA/QNBBYEHwQn9DDUOaRCdEs0U+RclGU0bcR2VH7Uh1SPxJgkoISo1LEkuWTBpMnU0fTaFOI06kTyRPpFAkUKNRIVGgUh1Sm1MYU5RUEFSMVQdVglX9VndW8VdrV+RYXVjWWU9Zx1o/WrZbLlulXBxckl0JXX9d9V5rXuBfVl/LYEFgtmEqYZ9iFGKJYv1jcmPmZFpkzmVDZbdmK2afZxNnh2f7aG9o42lYacxqQGq0ayhrnGwRbIVs+W1ubeJuVm7Kbz9vs3AncJxxEHGFcflybXLic1Zzy3Q/dLN1KHWcdhF2hXb6d25343hXeMx5QHm1eil6nnsSe4d7+w=="
        ),
        Raw(
            "2a00641ffda460ae5184bef8fd0f34b8d0f1d5ce2d890a6a1de6fbfb56532dce", "Rose Vintage",
            0, 0, 0, 0, 0, -5,
            "gICAj26rgF13iGA4gICAj4OAgICAk3Kb",
            "B08HTwdPB08HTweUB9sIIwhqCLEI+Ak/CYcJzgoWCl4KpgruCzYLfgvHDBAMWQyiDOwNNg2ADcoOFQ5gDqwO9w9ED5AP3RAqEHgQxhEVEWQRsxIDElQSpRL2E0gTmxPuFEIUlhTrFUEVlxXuFkYWnhb3F1AXqxgGGGEYvhkbGXkZ1xo2GpYa9htXG7kcGxx9HOAdRB2oHgwecR7XHzwfoyAJIHAg2CE/IaciDyJ4IuEjSiOzJBwkhiTwJVolxCYvJpknAyduJ9koQyiuKRkphCnuKlkqxCsuK5ksAyxtLNgtQS2rLhUufi7nL1AvuTAiMIow8TFZMcAyJzKNMvMzWTO+NCM0iDTsNVA1szYXNno23TdAN6I4BThnOMo5LDmOOfE6Uzq1Oxg7ejvdPEA8oz0GPWo9zj4yPpY++z9gP8ZALECSQPlBYEHIQjFCmkMDQ25D2ERERLBFHUWLRflGaUbZR0pHvEgvSKJJF0mNSgNKe0r0S25L6UxlTOJNYU3gTmFO4k9lT+lQblD0UXtSAlKLUxVToFQrVLhVRVXTVmNW8leDWBVYp1k6Wc5aY1r4W45cJFy8XVRd7F6FXx9fumBVYPBhjGIoYsVjY2QBZJ9lPmXdZn1nHWe9aF5o/2mgakFq42uFbChsym1tbhBus29Wb/lwnXFBceRyiHMsc9B0dA=="
        ),
        Raw(
            "8cb0fba31ff25f7434d7f1c753f5d3e1e1ed41784539770a6ec4adc6bdd0bad3", "Setouchi Blue",
            0, -35, 0, 9, 0, -13,
            "gICAgICAgICAgICAgICAgICAgICAgICA",
            null
        ),
        Raw(
            "b2d9b01ed879a45eec531d0228fb02a850ad7b823a2860214b95404ced6da01a", "Sky Mist",
            0, 0, 0, 0, 0, 5,
            "gHmAh26rgF13jFI6gICAVodugICAk1+J",
            "CzMLMwszCzMLMwtEC1YLaAt6C4wLnguxC8ML1wvqC/4MEwwoDD0MVAxrDIIMmwy0DM4M6A0EDSENPw1dDX0Nng3ADeQOCA4uDlUOfg6oDtQPAQ8wD2APkg/GD/sQMhBsEKYQ4xEiEWMRphHrEjISexLHExQTZBO2FAkUXxS2FRAVaxXIFicWhxbpF00XshgZGIIY6xlXGcMaMRqgGxAbghv1HGkc3h1UHcoeQh67HzUfryArIKchIyGhIh8inSMcI5wkHCScJR0lniYfJqEnIyelKCcoqSkrKa0qLyqxKzMrtSw2LLgtOS25LjkuuS84L7cwNTCzMTExrjIqMqczIzOeNBo0lTUQNYo2BTZ/Nvk3czftOGc44TlbOdQ6TjrIO0I7uzw1PK89KT2kPh4+mT8UP49ACkCGQQJBfkH7QnhC9UNzQ/FEcETvRW9F70ZwRvFHc0f1SHlI/EmBSgZKjEsTS5pMIkyrTTVNv05LTtdPZU/zUIJRElGjUjZSyVNdU/FUh1UeVbVWTVbmV4BYG1i3WVNZ8FqOWyxbzFxsXQxdrl5QXvJflmA6YN5hg2IpYs9jdmQdZMVlbmYXZsBnamgUaL9pamoWasJrbmwbbMhtdm4jbtJvgHAvcN5xjXI8cuxznHRMdP11rXZedw93wHhxeSJ51HqFezd76HyafUt9/Q=="
        ),
        Raw(
            "b93eade0b6468c28d94659a92601752151a6150cb648d5edb6cbfa1eba059754", "Soft Film",
            -38, -64, 52, -33, -40, -10,
            "gICAgICAgICAgICAgICAgICAgICAgICA",
            null
        ),
        Raw(
            "386409e289a1665487902351685a45eb17d5f283aec88339f7227d2c26917526", "Soft Glow",
            0, 0, 0, 0, 0, 3,
            "gIWDgYR2an2AW4xpgICAgICAgICAi4CA",
            "AAAAbgDdAUsBugIoApYDBQN0A+IEUQTABS8FnwYOBn4G7QddB80IPgiuCR8JkAoBCnMK5AtWC8kMOwyuDSINlQ4JDn4O8g9nD90QUxDJEUARtxIvEqcTIBOZFBIUjRUHFYIV/hZ6FvcXdRfzGHEY8BlvGe8acBrxG3Ib9Bx3HPodfR4BHoUfCh+PIBQgmiEgIaciLiK2Iz0jxiROJNclYCXqJnQm/ieIKBMonikpKbUqQSrNK1kr5ixzLQAtjS4bLqkvNy/FMFMw4jFwMf8yjjMdM600PDTMNVs16zZ7Nws3mzgrOLs5SznbOmw6/DuMPB08rT0+Pc4+Xz7vP39AEECgQTBBwEJQQuBDcEQARJBFIEWvRj9GzkddR+xIe0kKSZlKJ0q1S0NL0UxfTOxNeU4GTpNPIE+sUDhQxFFPUdpSZVLwU3pUBFSOVRdVoFYpVrFXOVfBWEhYz1lVWdtaYVrmW2tb71xzXPddel39Xn9fAF+CYAJgg2ECYYJiAGJ/Yv1jemP3ZHRk8GVrZedmYWbcZ1Zn0GhJaMJpOmmzaipqomsZa5BsB2x9bPNtaG3dblJux288b7BwJHCXcQtxfnHxcmRy1nNJc7t0LXSedRB1gXXydmN21HdFd7V4JniWeQZ5dnnmelZ6xns2e6V8FXyEfPR9Y33TfkJ+sX8hf5B//w=="
        ),
        Raw(
            "1b0b37b884574266b7fbb2cf3565a7011da48551a80e1146fdded0ddc11335fb", "Cool Sun Kiss",
            -10, -76, -79, -83, 17, 0,
            "ioCAZYCAdXCAcmaAhI6AgJ6AgGp0gICA",
            null
        ),
        Raw(
            "f7575f53f0b0d86f98dda815ba8d04a81baebfec34444aed2fc3ce33f3ad1739", "Warm Sun Kiss",
            -10, -76, -79, -83, -18, 0,
            "ioCAZYCAdXCAcmaAhI6AgJ6AgGp0gICA",
            null
        ),
        Raw(
            "bd2cf970979bfdf15f125ef46fd0ff233fd576029d41effdeec4708af1e083bd", "Sunset Film",
            50, 0, 45, 5, -20, -25,
            "gIGPiIiUbICPgICAgDQ2gB8cgICAgICA",
            null
        ),
        Raw(
            "877a7c1d0051c3cf06eef1ebe66e2d33da87bd628d999f68eb9036f20a343e3d", "Sunset Glow",
            0, 0, 0, 0, 0, 0,
            "mYpshaiVbGyeYmxYYmKAYmeUwU6AnliK",
            "B4cHowe/B9sH9wgTCC8ITAhpCIYIpAjDCOIJAQkhCUIJZAmGCakJzgnzChkKQApoCpIKvAroCxULQwtzC6UL1wwMDEIMeQyyDO0NKg1pDakN6w4wDnYOvw8JD1YPpQ/3EEoQoBD4EVIRrhINEm4S0RM3E54UCBR1FOQVVRXIFj4WthcwF60YLBiuGTIZuBpBGswbWhvqHHwdER2pHkMe3x9+IB8gwyFpIhIiviNsJBwkzyWFJjwm9yezKHEpMin0KrgrfSxFLQ0t1y6iL24wPDEKMdkyqDN5NEk1GjXsNr03jzhhOTI6AzrUO6Q8dD1DPhI+3z+sQHdBQUIKQtJDmERdRSBF4kajR2JIIEjdSZhKUksKS8FMd00rTd5Oj09AT+5Qm1FHUfJSm1NDU+lUjlUxVdNWdFcTV7BYTVjoWYFaGVqvW0Vb2FxqXPtdil4YXqVfMF+5YEFgyGFNYdFiU2LVY1Vj02RQZM1lR2XBZjlmsGcmZ5toD2iBaPJpY2nSakBqrWsZa4Rr7mxXbL9tJm2MbfFuVW64bxtvfG/dcD1wnHD7cVhxtXIRcmxyx3Mhc3pz03QrdIJ02XUvdYR12XYudoJ21Xcod3t3zHgeeG94wHkQeWB5r3n/ek56nHrqezh7hnvTfCF8bny6fQd9VH2gfex+OH6EftB/HH9of7N//w=="
        ),
        Raw(
            "1b4e7591203a4326dc91835945553aee5df39094c16565467b97628ecec0a33b", "Teal and Orange",
            25, 10, -25, 4, 0, 0,
            "jZmed62AgIiAgICAgMaAU6OUgICArYCA",
            null
        ),
        Raw(
            "4a4665eca8d71848bc09c1279e8e7412e4c16c3076b4d5aa09608cebfba00e33", "Gentle Clarity",
            0, 0, 0, 0, 0, 15,
            "jnaDjIWNeHuKjXaSgICAbImHkn2EkYCD",
            "BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBCsEYQSdBN0FIQVoBbEF/QZLBpsG7gdCB5gH8QhLCKcJBglmCcgKLAqTCvsLZQvSDEEMsg0lDZoOEg6LDwcPhhAGEIkRDhGVEh8SqxM5E8oUXRTyFYoWJRbCF2EYAxioGU8Z+RqlG1UcBhy7HXIeLB7pH6ggayEwIfciwSONJFwlLCX+JtInpyh+KVYqLysJK+Qsvy2bLngvVDAxMQ4x6zLHM6M0fjVZNjI3CzfiOLk5jTpgOzI8ATzPPZo+ZD8qP+5AsEFuQipC40OZRExE/EWpRlRG/EeiSEVI5kmESh9KuEtPS+NMdU0FTZNOH06oTy9PtVA4ULlROVG2UjJSrFMkU5tUD1SDVPRVZFXTVkBWrFcWV39X51hNWLNZF1l6WdxaPVqdWvtbWlu3XBNcb1zJXSNdfV3WXi5ehl7dXzNfiV/fYDRgiWDeYTJhhWHZYixifmLRYyNjdGPGZBdkaWS6ZQplW2WsZfxmTGadZu1nPWeNZ95oLmh+aM9pH2lwacFqEWpiarRrBWtXa6lr+2xNbKBs821HbZtt725Dbphu7W9Db5lv73BFcJxw83FLcaJx+nJScqtzBHNcc7Z0D3RpdMN1HXV3ddJ2LHaHduJ3PneZd/V4UHiseQh5ZHnBeh16eg=="
        ),
        Raw(
            "b125d4cf8ad4ad26580b9e1f1cdde75dd90c878f33aac9bc575b409bf05e7b72", "Turquoise Blue",
            0, 0, 0, 0, 0, 5,
            "gHt3gHuAinuAgHaAgICAYoCAgGxidnZh",
            "B4cHhwejB78H2gf2CBMILwhMCGoIiAinCMYI5wkICSoJTQlxCZYJvQnlCg4KOQplCpIKwgrzCyULWguRC8kMBAxBDIAMwQ0FDUsNlA3fDi0OfQ7RDycPgA/cEDsQnRECEWoR1BJCErITJBOZFBAUihUHFYUWBhaJFw8XlhgfGKsZOBnIGlka7BuBHBccrx1JHeQegR8fH74gXyEBIaUiSSLvI5UkPSTlJY8mOSbkJ5AoPCjpKZcqRSr0K6IsUi0BLbEuYS8QL8AwcDEgMdAygDMvM940jDU7Neg2ljdCN+44mjlEOe46lzs/O+Y8jD0xPdU+dz8YP7hAV0D0QZBCKkLDQ1pD8ESERRhFqUY6RslHV0fkSG9I+UmCSgpKkUsXS5xMIEyiTSRNpU4lTqRPIk+gUBxQmFETUY1SB1J/UvhTb1PmVF1U01VIVb1WMValVxlXjFf+WHFY41lVWcZaOFqpWxpbi1v7XGxc3V1NXb1eLl6eXw9fgF/wYGFg0mFEYbViJ2KZYwtjfmPxZGRk12VLZcBmNGapZx5nlGgKaIBo9mltaeNqW2rSa0prwWw6bLJtK22jbhxulm8Pb4lwA3B9cPdxcXHscmdy4XNcc9h0U3TOdUp1xnZCdr53One2eDJ4rnkread6JHqhex17mnwXfJR9EX2Ofgt+iH8Ff4J//w=="
        ),
        Raw(
            "a9888e7ba4dafdee202cda8dcb3fedaabc85cafa65f2f888fa7ecc820fbdea6c", "Vintage Color",
            0, 0, 0, 0, 0, 13,
            "gICAgICAgICAgG2AdYCAdoCAgICAgICA",
            "BwcHIQc7B1YHcAeKB6UHwAfbB/YIEggtCEkIZgiDCKAIvQjbCPoJGQk5CVkJeQmbCb0J4AoDCicKTApyCpgKwAroCxELOwtmC5ILwAvuDB0MTQx/DLEM5Q0aDVENiA3BDfsONw50DrIO8g80D3YPuxABEEgQkRDcESkRdxHHEhgSbBLBExgTcBPLFCcUhBTjFUQVphYKFm8W1hc+F6gYExh/GO0ZXBnNGj8ashsmG5wcExyLHQQdfx36Hnce9R90H/QgdSD3IXoh/SKCIwgjjyQWJJ8lKCWyJj0mySdVJ+IocCj+KY4qHSquKz8r0CxiLPUtiC4cLrAvRS/ZMG8xBTGbMjEyyDNfM/Y0jjUlNb02VTbuN4Y4Hzi3OVA56TqBOxo7szxMPOQ9fT4VPq0/Rj/eQHVBDUGkQjtC0kNpQ/9ElUUqRb9GVEboR3xID0iiSTRJxkpXSuhLeEwHTJZNJU2yTkBOzU9ZT+RQcFD6UYVSDlKXUyBTqFQwVLhVP1XFVktW0VdWV9tYX1jjWWZZ6lpsWu9bcVvyXHRc9V11XfZedl71X3Vf9GByYPFhb2HtYmpi6GNlY+FkXmTaZVZl0mZOZslnRGe/aDpotWkvaalqI2qdaxdrkWwKbIRs/W12be9uaG7hb1lv0nBKcMNxO3GzcixypHMcc5R0DHSEdPx1dQ=="
        ),
        Raw(
            "80d9bd7f210f3f55480b4fbb928763b94c3c26a4364ff20d896ab37d75c1cce3", "Vintage Vibe",
            50, -21, -15, 29, -7, 20,
            "hW9xhHBnbmeAgW2AlzGAfIBqmWeAZ2eA",
            null
        ),
        Raw(
            "980ff2d2de250f347009d61079be1ee889bb3b925e49b0b35c5e9aa143ab14c1", "Vital Film",
            -4, 54, -17, 0, -3, 0,
            "eIh6hYmCc2p31VRLsaVrYqtZfI6Ah491",
            null
        ),
        Raw(
            "5dcf969ef130443ea2fae42027db15800eb2c58d96b4ce8ca2cf69bda6c26429", "Warm Street",
            36, -51, 64, 33, -10, 7,
            "kJq2ebyXUbuMgaGbu0+Afn2AOFNvgICA",
            null
        ),
        Raw(
            "3b3a55d016485725f311dbc20eb9417606362186143559c4814ab376469efb81", "Warm Lowlight",
            5, 30, 10, 25, 0, 15,
            "gICAgICAgICAmYCAioCAj4CAioCAgICA",
            null
        ),
        Raw(
            "c3ed7d80ab4b91f56b32f591454c0298c332cf4eaf8dea2b4b4e415e9153d5a7", "Warm Portrait",
            0, 0, 0, 0, 0, 8,
            "gICAgICAgICAhXaAgICAgICAgICAgICQ",
            "AAAAZwDPATYBngIGAm0C1QM9A6UEDgR2BN8FSAWxBhsGhAbvB1kHxAgvCJsJBwlzCeAKTQq7CykLmAwIDHgM6A1aDcwOPg6xDyUPmhAPEIUQ/BF0EewSZRLfE1oT1hRTFNEVTxXPFlAW0RdUF9gYXBjiGWkZ8Rp6GwUbkBwdHKsdOh3KHloe7B9/IBMgqCE9IdQiayMDI5wkNiTRJWwmCCakJ0En3yh+KRwpvCpcKvwrnSw/LOEtgy4lLsgvazAPMLIxVjH6Mp8zQzPoNI01MTXWNns3IDfFOGk5DjmzOlc6/DugPEQ85z2LPi4+0T90QBZAuEFZQfpCm0M7Q9tEekUZRbdGVUbyR49IK0jHSWJJ/UqXSzBLyUxhTPlNkE4mTrxPUU/lUHlRC1GdUi9Sv1NPU95UbFT6VYZWEladVydXsFg4WL9ZRVnLWk9a01tWW9dcWFzXXVZd015QXstfRl+/YDdgrmEkYZliDGJ/YvBjYGPPZD1kqWUUZX5l52ZOZrVnGWd9Z99oQGifaP1pWmm1ag9qaGrAaxZra2u/bBFsY2yzbQJtUG2dbeluNG5+bsdvD29Wb51v4nAncGpwrXDvcTFxcXGxcfFyL3Jucqty6HMkc2Bzm3PWdBB0SnSEdL109XUudWZ1nnXVdg12RHZ6drF26Hced1V3i3fBd/d39w=="
        ),
        Raw(
            "5039ec776c133ceeab61fbd3f7ec62b8df454ec42817cdba880c4f375d4abc22", "Honey Warm",
            29, -22, 14, 22, 0, 20,
            "eqWQg4mTUptggICAgICAgICAgICAgICA",
            null
        ),
    )

    val ALL: List<CuratedFilter> = RAW.map {
        CuratedFilter(
            id = sha256Hex(it.sourceSha256 + ID_SALT),
            name = it.name,
            sourceSha256 = it.sourceSha256,
            contrast = it.contrast,
            highlights = it.highlights,
            shadows = it.shadows,
            whites = it.whites,
            blacks = it.blacks,
            saturation = it.saturation,
            colorMixerBase64 = it.colorMixer,
            toneCurveBase64 = it.toneCurve
        )
    }

    private val indexById: Map<String, CuratedFilter> = ALL.associateBy { it.id }

    fun byId(id: String?): CuratedFilter? = if (id == null) null else indexById[id]

    fun byName(name: String?): CuratedFilter? =
        if (name == null) null else ALL.firstOrNull { it.name == name }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }
}
