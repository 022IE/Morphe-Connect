package pl.morpheconnect.companion
import android.graphics.*
import android.graphics.drawable.Drawable

internal class MccIcon(private val name:String,private val color:Int):Drawable() {
    private val p=Paint(3)
    override fun draw(canvas:Canvas) {
        canvas.save()
        val size=minOf(bounds.width(),bounds.height()).toFloat()
        canvas.translate(bounds.left+(bounds.width()-size)/2f,bounds.top+(bounds.height()-size)/2f)
        canvas.scale(size/24f,size/24f)
        p.color=color;p.strokeWidth=1.65f;p.strokeCap=Paint.Cap.ROUND;p.strokeJoin=Paint.Join.ROUND;p.style=Paint.Style.STROKE
        fun l(a:Float,b:Float,c:Float,d:Float)=canvas.drawLine(a,b,c,d,p)
        fun path(vararg xy:Float, fill:Boolean=false) { val q=Path();q.moveTo(xy[0],xy[1]);for(i in 2 until xy.size step 2)q.lineTo(xy[i],xy[i+1]);if(fill)q.close();p.style=if(fill)Paint.Style.FILL else Paint.Style.STROKE;canvas.drawPath(q,p);p.style=Paint.Style.STROKE }
        fun dot(x:Float,y:Float,r:Float=1.3f){p.style=Paint.Style.FILL;canvas.drawCircle(x,y,r,p);p.style=Paint.Style.STROKE}
        when(name) {
            "wave" -> listOf(7f,14f,21f,13f,6f).forEachIndexed{i,h->l(3f+4.5f*i,12-h/2,3f+4.5f*i,12+h/2)}
            "menu" -> for(y in listOf(6f,12f,18f))l(3f,y,21f,y)
            "search" -> {canvas.drawCircle(10f,10f,6f,p);l(14.5f,14.5f,21f,21f)}
            "more" -> listOf(5f,12f,19f).forEach{dot(12f,it)}
            "device" -> {canvas.drawRoundRect(2f,4f,22f,17f,2f,2f,p);l(8f,21f,16f,21f);l(12f,17f,12f,21f);dot(18f,13f,.8f)}
            "wifi" -> {for(r in listOf(7f,12f,17f))canvas.drawArc(12-r,19-r,12+r,19+r,225f,90f,false,p);dot(12f,19f)}
            "chevron" -> path(9f,5f,16f,12f,9f,19f)
            "play" -> path(8f,3.5f,21f,12f,8f,20.5f,fill=true)
            "pause" -> {p.style=Paint.Style.FILL;canvas.drawRoundRect(6f,4f,10f,20f,1f,1f,p);canvas.drawRoundRect(14f,4f,18f,20f,1f,1f,p)}
            "prev" -> {path(19f,4f,7f,12f,19f,20f,fill=true);p.style=Paint.Style.FILL;canvas.drawRect(4f,4f,6.5f,20f,p)}
            "next" -> {path(5f,4f,17f,12f,5f,20f,fill=true);p.style=Paint.Style.FILL;canvas.drawRect(17.5f,4f,20f,20f,p)}
            "transfer" -> {path(3f,7f,20f,7f,16f,3f);l(20f,7f,16f,11f);path(21f,17f,4f,17f,8f,13f);l(4f,17f,8f,21f)}
            "queue" -> {for(y in listOf(5f,12f,19f)){dot(3f,y,.9f);l(7f,y,21f,y)}}
            "volume" -> {path(3f,9f,7f,9f,12f,4f,12f,20f,7f,15f,3f,15f,3f,9f);canvas.drawArc(9f,5f,22f,19f,-55f,110f,false,p);canvas.drawArc(7f,1f,26f,23f,-50f,100f,false,p)}
            "radio" -> {dot(12f,9f);path(8f,22f,12f,12f,16f,22f);l(8f,18f,16f,18f);for(r in listOf(5f,9f)){canvas.drawArc(12-r,9-r,12+r,9+r,135f,90f,false,p);canvas.drawArc(12-r,9-r,12+r,9+r,-45f,90f,false,p)}}
        }
        canvas.restore()
    }
    override fun setAlpha(alpha:Int){p.alpha=alpha;invalidateSelf()}
    override fun setColorFilter(filter:ColorFilter?){p.colorFilter=filter;invalidateSelf()}
    @Deprecated("Deprecated in Android") override fun getOpacity()=PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth()=24
    override fun getIntrinsicHeight()=24
}
