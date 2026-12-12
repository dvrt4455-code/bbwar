package best.spaghetcodes.bbwar.commands

import best.spaghetcodes.bbwar.DuckDueller
import gg.essential.api.EssentialAPI
import gg.essential.api.commands.Command
import gg.essential.api.commands.DefaultHandler

class ConfigCommand : Command("bbwar") {

    @DefaultHandler
    fun handle() {
        EssentialAPI.getGuiUtil().openScreen(DuckDueller.config?.gui())
    }
}
