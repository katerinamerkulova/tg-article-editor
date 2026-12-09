package org.channeleditor

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.UUID

internal object Demo {
    private fun line(value: String, style: String = "", title: Boolean = false) =
        ContentBlock("text", value, if (style.isEmpty()) emptyList() else listOf(StyleEntity(style, 0, value.length)), heading = title)

    fun open(screen: Activity, button: View) {
        button.isEnabled = false
        val app = screen.applicationContext
        Thread {
            val result = runCatching {
                val image = Bitmap.createBitmap(1200, 640, Bitmap.Config.ARGB_8888)
                app.getDrawable(R.drawable.coast)!!.apply {
                    setBounds(0, 0, image.width, image.height)
                    draw(Canvas(image))
                }
                val bytes = ByteArrayOutputStream()
                check(image.compress(Bitmap.CompressFormat.JPEG, 94, bytes))
                val name = UUID.randomUUID().toString() + ".jpg"
                PhotoStore.persist(app, name, bytes.toByteArray().inputStream())
                val blocks = listOf(
                    line("До маяка пешком", "bold", true),
                    line("На карте до маяка было двадцать минут. Мы шли два часа. Сначала искали в траве упавшую грушу, потом сели на тёплые камни смотреть, как лодка идёт против ветра."),
                    ContentBlock("photo", name = name, width = 1200, height = 640),
                    line("Зачем выходить пораньше", "subheading"),
                    line("К полудню тропа над бухтой раскаляется. А утром здесь пахнет чабрецом, и на обратном пути ещё можно успеть за хлебом в портовую пекарню."),
                    line("У маяка я впервые за утро посмотрела на часы. И тут же убрала их в рюкзак.", "quote"),
                    line("Если пойдёшь тем же путём, возьми воду. И оставь себе лишний час на камни, лодки и груши."),
                    line("Как устроены маяки", "url:https://ru.wikipedia.org/wiki/Маяк")
                )
                LocalDiaryStore.get(app).save(0, LocalDate.now().toString(), blocks)
            }
            screen.runOnUiThread {
                if (screen.isDestroyed || screen.isFinishing) return@runOnUiThread
                button.isEnabled = true
                result.onSuccess {
                    screen.startActivity(Intent(screen, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_ID, it.id))
                }.onFailure { Toast.makeText(screen, "Не удалось создать пример", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}
