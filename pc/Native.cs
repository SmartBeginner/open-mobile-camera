using System.Runtime.InteropServices;

namespace OMC;

internal static unsafe partial class Native
{
    private const string Dll = "omc-media.dll";

    [LibraryImport(Dll)] internal static partial IntPtr cc_dec_create(int hevc, int gpu, out int hr);
    [LibraryImport(Dll)] internal static partial int cc_dec_gpu(IntPtr d);
    [LibraryImport(Dll)] internal static partial void cc_dec_free(IntPtr d);
    [LibraryImport(Dll)] internal static partial int cc_dec_push(IntPtr d, byte* data, int len, long pts);
    [LibraryImport(Dll)] internal static partial void cc_dec_size(IntPtr d, out int w, out int h);
    [LibraryImport(Dll)] internal static partial int cc_dec_bgra(IntPtr d, IntPtr dst, int stride, int w, int h, int step);
    [LibraryImport(Dll)] internal static partial int cc_pub_open();
    [LibraryImport(Dll)] internal static partial void cc_pub_decoded(IntPtr d);
    [LibraryImport(Dll)] internal static partial void cc_pub_touch();
    [LibraryImport(Dll)] internal static partial void cc_pub_bgra(byte* src, int stride, int w, int h);
    [LibraryImport(Dll)] internal static partial void cc_usb_limit(int width);
    [LibraryImport(Dll)] internal static partial int cc_usb_start();
    [LibraryImport(Dll)] internal static partial void cc_usb_stop();
    [LibraryImport(Dll)] internal static partial int cc_usb_state(out int w, out int h, out int frames, out int error);
    [LibraryImport(Dll, StringMarshalling = StringMarshalling.Utf16)]
    internal static partial IntPtr cc_rec_open(string path, int hevc, int w, int h, int fps, byte* csd, int csdLen, int audio, out int hr);
    [LibraryImport(Dll)] internal static partial int cc_rec_video(IntPtr r, byte* d, int len, long t, long dur, int key);
    [LibraryImport(Dll)] internal static partial int cc_rec_audio(IntPtr r, byte* d, int len, long t);
    [LibraryImport(Dll)] internal static partial int cc_rec_close(IntPtr r);
}
