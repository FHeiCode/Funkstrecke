Veraltete Modemwerte bei schneller Fahrt

- Seit 2.33.0 fragt die App bei schneller Fahrt alle 3–5 s nach den Zellen. Android lieferte dann oft nur den zwischengespeicherten Stand: dieselbe Zelle mit demselben Pegel und Timing Advance über bis zu 65 km. Daraus ließ sich keine Station orten.
- Solche veralteten Werte werden jetzt erkannt und nicht mehr als Messpunkt gespeichert.
- Die App fragt dann automatisch seltener (bis zu 10 s länger), bis das Modem wieder frische Werte liefert.
- Die Benachrichtigung zeigt, wie viele Scans veraltet waren.
