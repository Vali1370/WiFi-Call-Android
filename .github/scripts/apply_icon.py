from pathlib import Path

res = Path("app/src/main/res")
(res / "drawable").mkdir(parents=True, exist_ok=True)
(res / "mipmap-anydpi").mkdir(parents=True, exist_ok=True)
(res / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)

(res / "drawable/ic_launcher_background.xml").write_text("""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#071B45" android:pathData="M0,0h108v108h-108z"/>
    <path android:fillColor="#0759C7" android:pathData="M0,0h108v108h-108z"/>
    <path android:fillColor="#071B45" android:pathData="M0,78L108,42v66H0z"/>
</vector>
""")
(res / "drawable/ic_launcher_foreground.xml").write_text("""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#00000000" android:pathData="M0,0h108v108h-108z"/>
    <path android:fillColor="#00000000" android:strokeColor="#35E7FF" android:strokeWidth="4.5" android:strokeLineCap="round"
        android:pathData="M27,29C41,15 67,15 81,29 M35,39C45,29 63,29 73,39 M44,49C49,44 59,44 64,49"/>
    <path android:fillColor="#FFFFFF" android:pathData="M25,54c-3,-3 -8,-2 -10,2l-3,6c-2,4 0,10 4,16 7,12 17,22 29,29 6,4 12,6 16,4l6,-3c4,-2 5,-7 2,-10L58,87c-2,-2 -5,-2 -7,0l-5,5c-8,-4 -16,-12 -20,-20l5,-5c2,-2 2,-5 0,-7z"/>
    <path android:fillColor="#FFFFFF" android:pathData="M53,57c0,-3 2,-5 5,-5h24c3,0 5,2 5,5v17c0,3 -2,5 -5,5H58c-3,0 -5,-2 -5,-5z"/>
    <path android:fillColor="#35DDF5" android:pathData="M87,61l10,-7c2,-1 4,0 4,3v17c0,3 -2,4 -4,3l-10,-7z"/>
</vector>
""")
(res / "mipmap-anydpi/ic_launcher.xml").write_text("""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="48dp" android:height="48dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#0759C7" android:pathData="M0,0h108v108h-108z"/>
    <path android:fillColor="#071B45" android:pathData="M0,78L108,42v66H0z"/>
    <path android:fillColor="#00000000" android:strokeColor="#35E7FF" android:strokeWidth="4.5" android:strokeLineCap="round" android:pathData="M27,29C41,15 67,15 81,29 M35,39C45,29 63,29 73,39 M44,49C49,44 59,44 64,49"/>
    <path android:fillColor="#FFFFFF" android:pathData="M25,54c-3,-3 -8,-2 -10,2l-3,6c-2,4 0,10 4,16 7,12 17,22 29,29 6,4 12,6 16,4l6,-3c4,-2 5,-7 2,-10L58,87c-2,-2 -5,-2 -7,0l-5,5c-8,-4 -16,-12 -20,-20l5,-5c2,-2 2,-5 0,-7z"/>
    <path android:fillColor="#FFFFFF" android:pathData="M53,57c0,-3 2,-5 5,-5h24c3,0 5,2 5,5v17c0,3 -2,5 -5,5H58c-3,0 -5,-2 -5,-5z"/>
    <path android:fillColor="#35DDF5" android:pathData="M87,61l10,-7c2,-1 4,0 4,3v17c0,3 -2,4 -4,3l-10,-7z"/>
</vector>
""")
(res / "mipmap-anydpi-v26/ic_launcher.xml").write_text("""<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background"/>
    <foreground android:drawable="@drawable/ic_launcher_foreground"/>
    <monochrome android:drawable="@drawable/ic_launcher_foreground"/>
</adaptive-icon>
""")
