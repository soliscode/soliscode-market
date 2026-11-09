// The build failed in market's own Checkstyle execution, on LayerIsolationMatching, and the parent's Checkstyle gate
// passed: a failure for another reason would not show that LayerIsolationMatching works.
def log = new File(basedir, 'build.log').text
assert log =~ /Failed to execute goal org\.apache\.maven\.plugins:maven-checkstyle-plugin:[^:]+:check \(market-rules\)/ :
    'expected the market-rules execution to fail'
assert log.contains('[LayerIsolationMatching]') : 'expected a LayerIsolationMatching finding'
assert !(log =~ /maven-checkstyle-plugin:[^:]+:check \(validate\) on project/) : "the parent's Checkstyle gate failed"
assert (log =~ /\[ERROR\] .*\.java:\d+(:\d+)?: /).size() == 1 : 'expected exactly one finding'
return true
