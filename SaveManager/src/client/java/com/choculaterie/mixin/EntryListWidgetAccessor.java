package com.choculaterie.mixin;

import net.minecraft.client.gui.components.AbstractSelectionList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(AbstractSelectionList.class)
public interface EntryListWidgetAccessor {
    @Accessor("itemHeight")
    int getItemHeight();

    @Invoker("getRowTop")
    int invokeGetRowTop(int index);
}
