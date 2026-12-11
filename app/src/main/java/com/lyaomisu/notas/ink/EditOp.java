package com.lyaomisu.notas.ink;

/** Una edicion reversible (patron command). Puede tocar tinta, imagenes o texto. */
public interface EditOp {
    void redo();
    void undo();
}
