package me.padej.jumper.jit;

import me.padej.jumper.ast.Expr;
import me.padej.jumper.ast.Exprs.*;
import me.padej.jumper.ast.FunctionNode;
import me.padej.jumper.ast.Stmts.*;
import me.padej.jumper.ast.VarType;
import me.padej.jumper.runtime.Builtins;

/**
 * Ownership proof for a primitive-only table literal in a loop. A reference may live
 * in one private array element and an optional local. Every other use must read
 * an existing primitive field. In particular, even copying a reference to a
 * second local or comparing object identities disqualifies the site.
 */
final class TableReuse {
    final TableLit literal;
    final int local;
    final int array;
    final Expr key;
    private final Assign store;
    private boolean freshArray;

    private TableReuse(TableLit literal, int local, Assign store) {
        this.literal = literal;
        this.local = local;
        this.store = store;
        Index index = (Index) store.target;
        array = ((Local) index.obj).slot;
        key = index.key;
    }

    private static Assign indexedStore(Block block, int i) {
        if (i < block.stmts.length && block.stmts[i] instanceof ExprStmt s
                && s.e instanceof Assign a && a.target instanceof Index ix && ix.obj instanceof Local) return a;
        return null;
    }

    static TableReuse candidate(Block block, int i) {
        if (block.stmts[i] instanceof VarDecl v && v.type == VarType.DYN && v.init instanceof TableLit t) {
            Assign next = indexedStore(block, i + 1);
            if (next != null && next.value instanceof Local l && l.slot == v.slot)
                return new TableReuse(t, v.slot, next);
            // Leave purely local temporaries to the JVM's escape analysis.
            return null;
        }
        Assign a = indexedStore(block, i);
        return a != null && a.value instanceof TableLit t ? new TableReuse(t, -1, a) : null;
    }

    boolean privateTo(FunctionNode fn) {
        return scan(fn.body, null, false) && freshArray;
    }

    private boolean tracked(int slot) {
        return slot == local || slot == array;
    }

    private boolean scan(Object node, Object parent, boolean inKey) {
        if (node instanceof FunctionNode) return false;
        if (node == store) {
            // The key can inspect the old element, but must not read the
            // newly declared local before it has been materialized.
            return scan(key, node, true) && (local >= 0 || scan(literal, node, false));
        }
        if (node instanceof VarDecl v && v.slot == array) {
            if (!(v.init instanceof Call c && c.callee instanceof Literal callee && callee.value == Builtins.ARRAY
                    && (c.args.length == 1 || c.args.length == 2 && c.args[1] instanceof Literal fill && fill.value == null)))
                return false;
            freshArray = true;
        }
        if (node instanceof Member m && literal.shape().indexOf(m.name) >= 0
                && !(parent instanceof Assign a && a.target == m)
                && !(parent instanceof CompoundAssign ca && ca.target == m)
                && !(parent instanceof IncGeneric)) {
            if (m.obj instanceof Local l && l.slot == local) return !inKey;
            if (m.obj instanceof Index ix && ix.obj instanceof Local l && l.slot == array)
                return scan(ix.key, ix, inKey);
        }
        if (node instanceof Local l && tracked(l.slot)
                || node instanceof AssignLocal a && tracked(a.slot)
                || node instanceof IncLocal i && tracked(i.slot)
                || node instanceof AddLocalConst add && tracked(add.slot)) return false;
        for (Object child : Captures.children(node)) if (!scan(child, node, inKey)) return false;
        return true;
    }
}
