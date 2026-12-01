// Seccion de PANTALLA e INTERFAZ de la tabla de ganchos (fase 3, spec 8e). Se incluye dentro del namespace anonimo de
// hooktable.cpp; hookTable() la concatena AL FINAL (despues de kEventHooks): no mueve los hookId de la fase 2.
// Firmas sondeadas en Android 15 / API 35: docs/notes/2026-12-01-ganchos-pantalla-android15.md. Todas las clases son
// del boot classpath (se arman en VMInit). Solo entrada: this y campos se leen en la location 0.
//
// Valores: activity.* (this); dialog.* (this, mShowing ANTES de la llamada: show con true o dismiss con false no hacen
// nada y el consumidor los ignora); window.add (vista raiz, LayoutParams.type, LayoutParams.mTitle); window.remove
// (vista raiz); ui.click/ui.longclick (this, listener que maneja el toque o null, View.mID).
// Todo se emite en la ENTRADA: un addView/removeView que luego lanza (BadTokenException, vista no agregada) igual sale.
// Las ventanas que WindowManagerGlobal.closeAll cierra al destruir la Activity no pasan por removeView: sus tramos
// se cierran con activity.destroy.
#define ACT "android/app/Activity"
#define DLG "android/app/Dialog"
#define WMG "android/view/WindowManagerGlobal"
#define VIEW "android/view/View"

const HookSpec kScreenHooks[] = {
    // performCreate(Bundle) solo delega en la de dos argumentos: se engancha esa (la llaman las dos rutas).
    {ACT, "performCreate", "(Landroid/os/Bundle;Landroid/os/PersistableBundle;)V", "screen", "activity.create", {THIS()}, {}},
    {ACT, "performResume", "(ZLjava/lang/String;)V", "screen", "activity.resume", {THIS()}, {}},
    {ACT, "performPause", "()V", "screen", "activity.pause", {THIS()}, {}},
    {ACT, "performDestroy", "()V", "screen", "activity.destroy", {THIS()}, {}},
    {DLG, "show", "()V", "screen", "dialog.show", {THIS(), FIELD(-1, "mShowing", "Z")}, {}},
    {DLG, "dismissDialog", "()V", "screen", "dialog.dismiss", {THIS(), FIELD(-1, "mShowing", "Z")}, {}},
    {WMG, "addView", "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;Landroid/view/Display;Landroid/view/Window;I)V",
     "screen", "window.add", {ARG(0), FIELD(1, "type", "I"), FIELD(1, "mTitle", "Ljava/lang/CharSequence;")}, {}},
    {WMG, "removeView", "(Landroid/view/View;Z)V", "screen", "window.remove", {ARG(0)}, {}},
    // mListenerInfo es null hasta el primer set*Listener: entonces el listener sale null (no UNREADABLE).
    {VIEW, "performClick", "()Z", "ui", "ui.click",
     {THIS(), FIELD(-1, "mListenerInfo.mOnClickListener", "Landroid/view/View$OnClickListener;"), FIELD(-1, "mID", "I")}, {}},
    {VIEW, "performLongClickInternal", "(FF)Z", "ui", "ui.longclick",
     {THIS(), FIELD(-1, "mListenerInfo.mOnLongClickListener", "Landroid/view/View$OnLongClickListener;"), FIELD(-1, "mID", "I")},
     {}},
};

#undef ACT
#undef DLG
#undef WMG
#undef VIEW
