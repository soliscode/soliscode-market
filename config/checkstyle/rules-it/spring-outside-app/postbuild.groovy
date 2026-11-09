// The build failed in market's own Checkstyle execution, on NoSpringAnnotationsOutsideApp, and the parent's Checkstyle gate
// passed: a failure for another reason would not show that NoSpringAnnotationsOutsideApp works.
def log = new File(basedir, 'build.log').text
assert log =~ /Failed to execute goal org\.apache\.maven\.plugins:maven-checkstyle-plugin:[^:]+:check \(market-rules\)/ :
    'expected the market-rules execution to fail'
assert log.contains('[NoSpringAnnotationsOutsideApp]') : 'expected a NoSpringAnnotationsOutsideApp finding'
assert !(log =~ /maven-checkstyle-plugin:[^:]+:check \(validate\) on project/) : "the parent's Checkstyle gate failed"
assert (log =~ /\[ERROR\] .*\.java:\d+(:\d+)?: /).size() == 1 : 'expected exactly one finding'
return true
