/* The virtio-gpu desktop uses x0tigervncserver for input and clipboard.
 * TigerVNC 1.16 grabs every damaged region even without RFB update requests.
 * Leave extension discovery intact (a missing extension enables polling),
 * but don't subscribe to damage on the root window. Only ubuntuvm-input
 * loads this library. Xtigervnc and window-stream need real pixel updates.
 */
#include <X11/extensions/Xdamage.h>

Damage XDamageCreate(Display *display, Drawable drawable, int level)
{
    (void)display;
    (void)drawable;
    (void)level;
    return None;
}

void XDamageDestroy(Display *display, Damage damage)
{
    (void)display;
    (void)damage;
}
