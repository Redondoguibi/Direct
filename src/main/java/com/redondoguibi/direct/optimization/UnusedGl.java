package com.redondoguibi.direct.optimization;

import com.redondoguibi.direct.backend.Dx12Shadow;

/**
 * DX12-only presentation (feature {@code direct.dx12_unused_gl}): while DX12 alone draws and shows the frame,
 * {@code VertexBuffer.draw}, {@code _clear} and framebuffer blits are already cancelled, so OpenGL's own image is never
 * built. The program binds and unbinds, uniform values, render-type texture filters and immediate vertex uploads that
 * only fed those draws are not sent either:
 * the DX12 mirror reads the program at {@code ShaderInstance.apply}, uniform values from their CPU buffers and vertices
 * from the {@code MeshData}, never from OpenGL. Once DX12 presents it keeps presenting for the session
 * ({@link Dx12Shadow#afterDisplay}); should OpenGL draw again anyway, the program cache is reset before its next bind
 * and every uniform is uploaded on every apply, as vanilla always does.
 */
public final class UnusedGl {
    private UnusedGl() {}

    /** OpenGL's draws are cancelled and its image is never shown. */
    public static boolean active() {
        return Dx12Shadow.SKIP_GL && Dx12Shadow.presenting();
    }

    /** A program bind was skipped: vanilla's cache of the bound program no longer matches OpenGL. */
    public static boolean programStale;

    /**
     * Inside {@code AbstractTexture.setFilter} while {@link #active()}: its two {@code glTexParameteri} calls are not
     * sent (the DX12 mirror still sees them at {@code _texParameter} HEAD). Every render type sets the filters again
     * when it is set up, so OpenGL gets them back as soon as it draws again; parameters set anywhere else still go.
     */
    public static boolean skipFilter;
}
