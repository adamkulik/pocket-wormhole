package xyz.znix.xftl.rendering

import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.newdawn.slick.opengl.ImageData
import org.newdawn.slick.opengl.ImageDataFactory
import org.newdawn.slick.opengl.InternalTextureLoader
import org.newdawn.slick.opengl.PNGDecoder
import xyz.znix.xftl.sys.ResourceContext
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream

// Note: bits of this are copy/pasted from Slick's InternalTextureLoader.

object TextureLoader {
    init {
        // Make sure we're using our modified copy of PNGDecoder.
        // This is a bit of an ugly place to put it, but it'll do.
        // Use reflection here, since Julk said this was causing issues
        // with Gradle compiling against Slick's class (though it should
        // always be correct at runtime).
        try {
            PNGDecoder::class.java.getField("FTL_MARKER")
        } catch (e: NoSuchFieldException) {
            throw RuntimeException("Couldn't verify modified PNG loader is in use", e)
        }
    }

    fun loadTexture(context: ResourceContext, imageData: ImageData): Texture {
        // Very heavily copied from InternalTextureLoader.

        val textureID = GL11.glGenTextures()
        val dstPixelFormat = GL11.GL_RGBA8
        val target = GL11.GL_TEXTURE_2D

        // bind this texture
        GL11.glBindTexture(target, textureID)

        // The game never tiles textures via GL_REPEAT (tiling is done by
        // drawing repeated quads), and with linear filtering REPEAT blends
        // the outermost pixel columns with the opposite edge of the texture
        // or its power-of-two padding - visible as dark fringes around
        // scaled (touch-UI) draws, eg the beacon-label pills on the jump
        // map. Clamp instead.
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)

        val width = imageData.width
        val height = imageData.height
        val hasAlpha = imageData.depth == 32

        val max = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE)
        if (imageData.texWidth > max || imageData.texHeight > max) {
            throw IOException("Attempt to allocate a texture to big for the current hardware")
        }

        val srcPixelFormat = if (hasAlpha) GL11.GL_RGBA else GL11.GL_RGB

        // Load the texture data into a byte array
        val textureBuffer = imageData.imageBufferData
        prepareForFiltering(imageData, hasAlpha)

        // produce a texture from the byte buffer
        GL11.glTexImage2D(
            target,
            0,
            dstPixelFormat,
            InternalTextureLoader.get2Fold(width),
            InternalTextureLoader.get2Fold(height),
            0,
            srcPixelFormat,
            GL11.GL_UNSIGNED_BYTE,
            textureBuffer
        )

        val tex = Texture(
            imageData.texWidth,
            imageData.texHeight,

            imageData.width,
            imageData.height,

            textureID
        )

        // Delete the OpenGL image when appropriate
        context.register(tex)

        return tex
    }

    /**
     * Rewrites the pixels in place, so that linear filtering of scaled draws
     * does not show artefacts on the edges of the art.
     *
     * This works on whole rows in a [ByteArray], because single-byte access to
     * a direct buffer is slow on Android.
     */
    private fun prepareForFiltering(imageData: ImageData, hasAlpha: Boolean) {
        val width = imageData.width
        val height = imageData.height
        val bpp = if (hasAlpha) 4 else 3
        val row = ByteArray(imageData.texWidth * bpp)

        val buf = imageData.imageBufferData.duplicate()
        buf.clear()

        for (y in 0 until height) {
            buf.position(y * row.size)
            buf.get(row)
            if (hasAlpha)
                premultiplyAlpha(row, width)
            replicateLastPixel(row, width, bpp)
            buf.position(y * row.size)
            buf.put(row)
        }

        // The row array still contains the last row of the art: replicate it
        // into the padding below, see replicateLastPixel.
        for (y in height until imageData.texHeight) {
            buf.put(row)
        }
    }

    /**
     * Premultiply the RGB channels by alpha. Linear filtering averages a
     * pixel's neighbours, and fully-transparent pixels have meaningless
     * RGB values (the PNGs keep their colour there - some black, some
     * the art's own colour), so filtering unpremultiplied data bleeds
     * those colours into edges of scaled draws. Filtering premultiplied
     * data is correct; the image shader divides the alpha back out after
     * sampling, so 1:1 nearest draws are restored to their original
     * values. See image_rect_frag.glsl.
     */
    private fun premultiplyAlpha(row: ByteArray, width: Int) {
        var off = 0
        while (off < width * 4) {
            val a = row[off + 3].toInt() and 0xFF
            if (a != 255) {
                row[off] = premultiply(row[off], a)
                row[off + 1] = premultiply(row[off + 1], a)
                row[off + 2] = premultiply(row[off + 2], a)
            }
            off += 4
        }
    }

    private fun premultiply(channel: Byte, alpha: Int): Byte {
        return (((channel.toInt() and 0xFF) * alpha + 127) / 255).toByte()
    }

    /**
     * Replicate the right column into the power-of-two padding: the padding
     * is otherwise transparent black (the decoder only writes width x height
     * pixels), and with linear filtering the outermost fragments of scaled
     * draws blend with it - darkening the right/bottom edges of
     * non-power-of-two art (eg the beacon-label pills' caps, whose rounded
     * ends sit against the pad). Left/top edges are texture edges and already
     * clamp cleanly. Nearest sampling never touches the padding, so 1:1 draws
     * are unaffected.
     */
    private fun replicateLastPixel(row: ByteArray, width: Int, bpp: Int) {
        for (i in width * bpp until row.size) {
            row[i] = row[i - bpp]
        }
    }

    fun loadImage(context: ResourceContext, imageData: ImageData): Image {
        val texture = loadTexture(context, imageData)
        return Image(
            0, 0,
            texture.imageWidth, texture.imageHeight,
            texture
        )
    }

    fun loadImage(context: ResourceContext, stream: InputStream, path: String): Image {
        val imageData = ImageDataFactory.getImageDataFor(path)

        // Discard the result, we'll get the same thing by calling imageBufferData later
        imageData.loadImage(BufferedInputStream(stream), false, null)

        return loadImage(context, imageData)
    }
}
