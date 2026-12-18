package io.github.aoguai.sesameag.task.antSports

import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.data.StatusFlags

internal fun AntSports.runSportsCenterWorkflow() {
    if (tiyubiz.value != true) {
        return
    }
    userTaskGroupQuery("SPORTS_DAILY_SIGN_GROUP")
    userTaskGroupQuery("SPORTS_DAILY_GROUP")
    userTaskRightsReceive()
    if (Status.hasFlagToday(StatusFlags.FLAG_ANTSPORTS_DAILY_SIGN_GROUP_DONE) &&
        Status.hasFlagToday(StatusFlags.FLAG_ANTSPORTS_DAILY_GROUP_DONE)
    ) {
        Status.setFlagToday(StatusFlags.FLAG_ANTSPORTS_TIYUBIZ_DONE)
    }
    participate()
}

internal fun AntSports.runBattleForFriendsWorkflow() {
    if (battleForFriends.value != true) {
        return
    }
    buyBackSoldSelfMember()
    if (trainFriend.value == true) {
        queryTrainItem()
    }
    buyMember()
}
